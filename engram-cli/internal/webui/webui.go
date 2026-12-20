// Package webui serves a dependency-free, single-page charting UI for one
// or more recordings. All data comes from JSON endpoints over the
// already-loaded recordings; the page itself is embedded in the binary.
package webui

import (
	_ "embed"
	"encoding/json"
	"fmt"
	"math"
	"net"
	"net/http"
	"sort"
	"strconv"
	"strings"
	"time"

	"github.com/IamCoder18/engram/engram-cli/internal/export"
	"github.com/IamCoder18/engram/engram-cli/internal/recording"
)

//go:embed assets/index.html
var indexHTML []byte

// Loaded is one recording opened by the serve command.
type Loaded struct {
	Label string
	Path  string
	Rec   *recording.Recording
}

// Server serves the UI for a fixed set of recordings.
type Server struct {
	recs []Loaded
	http *http.Server
}

// New builds a Server for the given recordings.
func New(recs []Loaded) *Server {
	s := &Server{recs: recs}
	mux := http.NewServeMux()
	mux.HandleFunc("/", s.handleIndex)
	mux.HandleFunc("/api/state", s.handleState)
	mux.HandleFunc("/api/series", s.handleSeries)
	mux.HandleFunc("/api/export", s.handleExport)
	s.http = &http.Server{
		Handler:      mux,
		ReadTimeout:  30 * time.Second,
		WriteTimeout: 120 * time.Second,
	}
	return s
}

// Listen binds addr and returns the listener, so callers can print the URL
// before serving.
func (s *Server) Listen(addr string) (net.Listener, error) {
	return net.Listen("tcp", addr)
}

// Serve serves on ln until it fails or the process exits.
func (s *Server) Serve(ln net.Listener) error {
	return s.http.Serve(ln)
}

func (s *Server) handleIndex(w http.ResponseWriter, r *http.Request) {
	if r.URL.Path != "/" {
		http.NotFound(w, r)
		return
	}
	w.Header().Set("Content-Type", "text/html; charset=utf-8")
	_, _ = w.Write(indexHTML)
}

// ---- JSON shapes ----

type topicJSON struct {
	ID           uint32   `json:"id"`
	Name         string   `json:"name"`
	JavaType     string   `json:"javaType"`
	ValueType    string   `json:"valueType"`
	Kind         string   `json:"kind"` // numeric | bool | text | unrecorded
	Publishes    int      `json:"publishes"`
	Unrecorded   int      `json:"unrecorded"`
	NumericCount int      `json:"numericCount"`
	FirstUs      *int64   `json:"firstUs"`
	LastUs       *int64   `json:"lastUs"`
	Min          *float64 `json:"min"`
	Max          *float64 `json:"max"`
	Mean         *float64 `json:"mean"`
	RateHz       float64  `json:"rateHz"`
	SampleValues []string `json:"sampleValues,omitempty"` // text topics: up to 8 distinct
}

type findingJSON struct {
	Code    string   `json:"code"`
	Message string   `json:"message"`
	Topics  []string `json:"topics"`
}

type captureJSON struct {
	Complete  bool          `json:"complete"`
	Finalized bool          `json:"finalized"`
	Declared  int           `json:"declared"`
	Observed  int           `json:"observed"`
	Findings  []findingJSON `json:"findings"`
}

type recJSON struct {
	ID            string      `json:"id"`
	Label         string      `json:"label"`
	OpMode        string      `json:"opMode"`
	FormatVersion uint32      `json:"formatVersion"`
	StartEpochMs  int64       `json:"startEpochMs"`
	DurationUs    int64       `json:"durationUs"`
	Events        int         `json:"events"`
	InitUs        int64       `json:"initUs"`
	StartUs       int64       `json:"startUs"`
	StopUs        int64       `json:"stopUs"`
	Truncated     bool        `json:"truncated"`
	Truncation    string      `json:"truncation,omitempty"`
	Capture       captureJSON `json:"capture"`
	Topics        []topicJSON `json:"topics"`
}

func finPtr(v float64, ok bool) *float64 {
	if !ok || math.IsNaN(v) || math.IsInf(v, 0) {
		return nil
	}
	return &v
}

func i64Ptr(v int64, ok bool) *int64 {
	if !ok {
		return nil
	}
	return &v
}

func topicKind(r *recording.Recording, t recording.TopicInfo) topicJSON {
	samples := r.SamplesByID(t.ID, 0, math.MaxInt64)
	kind := "unrecorded"
	numeric, bools := 0, 0
	var mn, mx, sum float64
	seenText := map[string]bool{}
	var texts []string
	for _, s := range samples {
		switch v := s.Value.(type) {
		case float64, float32, int32, int64:
			d, _ := recording.AsDouble(s.Value)
			if numeric == 0 {
				mn, mx = d, d
			} else {
				mn = math.Min(mn, d)
				mx = math.Max(mx, d)
			}
			sum += d
			numeric++
			kind = "numeric"
		case bool:
			bools++
			_ = v
		case string:
			if !seenText[v] && len(texts) < 8 {
				seenText[v] = true
				texts = append(texts, v)
			}
		case []byte:
			txt := recording.ToText(s.Value)
			if !seenText[txt] && len(texts) < 8 {
				seenText[txt] = true
				texts = append(texts, txt)
			}
		}
	}
	if kind != "numeric" && bools > 0 {
		kind = "bool"
		// Bool plots as 0/1 on the frontend.
		mn, mx, sum, numeric = 0, 0, 0, 0
		for _, s := range samples {
			if d, ok := recording.AsBoolFloat(s.Value); ok {
				if numeric == 0 {
					mn, mx = d, d
				} else {
					mn = math.Min(mn, d)
					mx = math.Max(mx, d)
				}
				sum += d
				numeric++
			}
		}
	} else if kind == "unrecorded" && len(texts) > 0 {
		kind = "text"
	}
	st := r.StatsByID(t.ID, 0, math.MaxInt64)
	out := topicJSON{
		ID: t.ID, Name: t.Name, JavaType: t.JavaType,
		ValueType: recording.ValueTypeName(t.DeclaredValueType),
		Kind:      kind, Publishes: t.PublishCount, Unrecorded: t.UnrecordedCount,
		NumericCount: numeric,
		FirstUs:      i64Ptr(t.FirstTimeUs, t.PublishCount > 0),
		LastUs:       i64Ptr(t.LastTimeUs, t.PublishCount > 0),
		Min:          finPtr(mn, numeric > 0), Max: finPtr(mx, numeric > 0),
		RateHz: st.AverageRateHz(),
	}
	if numeric > 0 {
		out.Mean = finPtr(sum/float64(numeric), true)
	}
	if kind == "text" {
		out.SampleValues = texts
	}
	return out
}

func (s *Server) handleState(w http.ResponseWriter, r *http.Request) {
	out := make([]recJSON, len(s.recs))
	for i, l := range s.recs {
		rec := l.Rec
		rep := rec.CaptureReportOf(nil)
		findings := make([]findingJSON, 0, len(rep.Findings))
		for _, f := range rep.Findings {
			topics := f.Topics
			if topics == nil {
				topics = []string{}
			}
			findings = append(findings, findingJSON{Code: f.Code, Message: f.Message, Topics: topics})
		}
		topics := make([]topicJSON, 0, len(rec.Topics()))
		for _, t := range rec.Topics() {
			topics = append(topics, topicKind(rec, t))
		}
		out[i] = recJSON{
			ID: fmt.Sprintf("f%d", i), Label: l.Label, OpMode: rec.OpModeName(),
			FormatVersion: rec.FormatVersion(), StartEpochMs: rec.StartEpochMs(),
			DurationUs: rec.DurationUs(), Events: rec.EventCount(),
			InitUs: rec.InitTimeUs(), StartUs: rec.StartTimeUs(), StopUs: rec.StopTimeUs(),
			Truncated: rec.IsTruncated(), Truncation: rec.TruncationReason(),
			Capture: captureJSON{
				Complete: rep.IsComplete(), Finalized: rep.Finalized,
				Declared: rep.DeclaredTopics, Observed: rep.ObservedTopics,
				Findings: findings,
			},
			Topics: topics,
		}
	}
	writeJSON(w, map[string]any{"recordings": out})
}

func writeJSON(w http.ResponseWriter, v any) {
	w.Header().Set("Content-Type", "application/json")
	data, err := json.Marshal(v)
	if err != nil {
		http.Error(w, err.Error(), http.StatusInternalServerError)
		return
	}
	_, _ = w.Write(data)
}

func (s *Server) lookup(id string) (Loaded, bool) {
	for i, l := range s.recs {
		if fmt.Sprintf("f%d", i) == id {
			return l, true
		}
	}
	return Loaded{}, false
}

func alignShift(r *recording.Recording, align string) int64 {
	switch align {
	case "init":
		if r.InitTimeUs() >= 0 {
			return r.InitTimeUs()
		}
	case "start":
		if r.StartTimeUs() >= 0 {
			return r.StartTimeUs()
		}
		fallthrough
	default:
		if r.InitTimeUs() >= 0 && align == "start" {
			return r.InitTimeUs()
		}
	}
	return 0
}

type pt struct {
	T int64   `json:"t"`
	V float64 `json:"v"`
}

func downsample(points []pt, method string, max int) []pt {
	if max <= 0 || len(points) <= max {
		return points
	}
	switch method {
	case "lttb":
		return lttb(points, max)
	case "mean":
		out := make([]pt, 0, max)
		for c := 0; c < max; c++ {
			lo := c * len(points) / max
			hi := (c + 1) * len(points) / max
			if hi <= lo {
				hi = lo + 1
			}
			sum := 0.0
			for _, p := range points[lo:hi] {
				sum += p.V
			}
			out = append(out, pt{T: points[lo].T, V: sum / float64(hi-lo)})
		}
		return out
	default: // minmax: keep extremes per bucket, in time order
		buckets := max / 2
		if buckets < 1 {
			buckets = 1
		}
		out := make([]pt, 0, max)
		for c := 0; c < buckets; c++ {
			lo := c * len(points) / buckets
			hi := (c + 1) * len(points) / buckets
			if hi <= lo {
				continue
			}
			mnI, mxI := lo, lo
			for i := lo + 1; i < hi; i++ {
				if points[i].V < points[mnI].V {
					mnI = i
				}
				if points[i].V > points[mxI].V {
					mxI = i
				}
			}
			if mnI == mxI {
				out = append(out, points[mnI])
			} else if mnI < mxI {
				out = append(out, points[mnI], points[mxI])
			} else {
				out = append(out, points[mxI], points[mnI])
			}
		}
		sort.SliceStable(out, func(i, j int) bool { return out[i].T < out[j].T })
		return out
	}
}

// lttb is Largest-Triangle-Three-Buckets downsampling.
func lttb(data []pt, threshold int) []pt {
	if threshold >= len(data) || threshold <= 0 {
		return data
	}
	out := make([]pt, 0, threshold)
	out = append(out, data[0])
	every := float64(len(data)-2) / float64(threshold-2)
	a := 0
	for i := 0; i < threshold-2; i++ {
		avgStart := int(float64(i+1) * every)
		avgEnd := int(float64(i+2) * every)
		if avgEnd > len(data) {
			avgEnd = len(data)
		}
		var avgT, avgV float64
		n := 0
		for k := avgStart; k < avgEnd; k++ {
			avgT += float64(data[k].T)
			avgV += data[k].V
			n++
		}
		if n > 0 {
			avgT /= float64(n)
			avgV /= float64(n)
		}
		rangeStart := int(float64(i)*every) + 1
		rangeEnd := int(float64(i+1)*every) + 1
		if rangeEnd > len(data) {
			rangeEnd = len(data)
		}
		best, bestArea := rangeStart, -1.0
		for k := rangeStart; k < rangeEnd; k++ {
			area := math.Abs(
				(float64(data[a].T)-avgT)*(float64(data[k].T)-float64(data[a].T)) -
					(float64(data[a].T)-float64(data[k].T))*(avgV-data[a].V))
			if area > bestArea {
				bestArea, best = area, k
			}
		}
		if best < len(data) {
			out = append(out, data[best])
			a = best
		}
	}
	out = append(out, data[len(data)-1])
	return out
}

func (s *Server) handleSeries(w http.ResponseWriter, r *http.Request) {
	q := r.URL.Query()
	loaded, ok := s.lookup(q.Get("rec"))
	if !ok {
		http.Error(w, "unknown recording", http.StatusBadRequest)
		return
	}
	topicName := q.Get("topic")
	info, ok := loaded.Rec.Topic(topicName)
	if !ok {
		http.Error(w, "unknown topic", http.StatusBadRequest)
		return
	}
	fromUs := int64(0)
	toUs := int64(math.MaxInt64)
	if v := q.Get("from"); v != "" {
		if n, err := strconv.ParseInt(v, 10, 64); err == nil {
			fromUs = n
		}
	}
	if v := q.Get("to"); v != "" {
		if n, err := strconv.ParseInt(v, 10, 64); err == nil {
			toUs = n
		}
	}
	maxPts := 2000
	if v := q.Get("max"); v != "" {
		if n, err := strconv.Atoi(v); err == nil && n > 0 {
			maxPts = n
		}
	}
	method := q.Get("method")
	if method == "" {
		method = "minmax"
	}
	shift := alignShift(loaded.Rec, q.Get("align"))
	samples := loaded.Rec.SamplesByID(info.ID, 0, math.MaxInt64)

	var points []pt
	var ticks []int64
	var texts []string
	seenText := map[string]bool{}
	var mn, mx, sum float64
	numeric := 0
	windowCount := 0
	for _, smp := range samples {
		t := smp.TimeUs - shift
		if t < fromUs || t > toUs {
			continue
		}
		windowCount++
		if v, ok := recording.AsDouble(smp.Value); ok {
			points = append(points, pt{T: t, V: v})
			if numeric == 0 || v < mn {
				mn = v
			}
			if numeric == 0 || v > mx {
				mx = v
			}
			sum += v
			numeric++
		} else if v, ok := recording.AsBoolFloat(smp.Value); ok {
			points = append(points, pt{T: t, V: v})
			if numeric == 0 || v < mn {
				mn = v
			}
			if numeric == 0 || v > mx {
				mx = v
			}
			sum += v
			numeric++
		} else {
			if len(ticks) < 5000 {
				ticks = append(ticks, t)
			}
			if str, isStr := smp.Value.(string); isStr && !seenText[str] && len(texts) < 32 {
				seenText[str] = true
				texts = append(texts, str)
			}
		}
	}
	total := len(points)
	points = downsample(points, method, maxPts)
	if points == nil {
		points = []pt{}
	}
	if ticks == nil {
		ticks = []int64{}
	}
	var mean *float64
	if numeric > 0 {
		m := sum / float64(numeric)
		mean = &m
	}
	resp := map[string]any{
		"rec": loaded.Label, "topic": topicName,
		"shiftUs": shift, "fromUs": fromUs, "toUs": toUs,
		"totalInWindow": windowCount, "numericInWindow": numeric,
		"points": points, "ticks": ticks, "texts": texts,
		"min": finPtr(mn, numeric > 0), "max": finPtr(mx, numeric > 0), "mean": mean,
		"downsampledFrom": total,
	}
	writeJSON(w, resp)
}

func (s *Server) handleExport(w http.ResponseWriter, r *http.Request) {
	q := r.URL.Query()
	loaded, ok := s.lookup(q.Get("rec"))
	if !ok {
		http.Error(w, "unknown recording", http.StatusBadRequest)
		return
	}
	format := strings.ToLower(q.Get("format"))
	if format == "" {
		format = "csv"
	}
	topic := q.Get("topic")
	var topicPtr *string
	if topic != "" {
		if _, ok := loaded.Rec.Topic(topic); !ok {
			http.Error(w, "unknown topic", http.StatusBadRequest)
			return
		}
		topicPtr = &topic
	}
	// Exporter window is in raw rel_time_us units.
	shift := alignShift(loaded.Rec, q.Get("align"))
	fromUs, toUs := int64(0), int64(math.MaxInt64)
	if v := q.Get("from"); v != "" {
		if n, err := strconv.ParseInt(v, 10, 64); err == nil {
			fromUs = n + shift
		}
	}
	if v := q.Get("to"); v != "" {
		if n, err := strconv.ParseInt(v, 10, 64); err == nil {
			toUs = n + shift
		}
	}
	ext := format
	if ext == "ndjson" {
		ext = "ndjson"
	}
	name := loaded.Label
	if topic != "" {
		name = strings.ReplaceAll(topic, "/", "_")
	}
	w.Header().Set("Content-Type", "application/octet-stream")
	w.Header().Set("Content-Disposition", fmt.Sprintf("attachment; filename=\"%s.%s\"", name, ext))
	var err error
	switch format {
	case "json":
		err = export.Json(loaded.Rec, w, topicPtr, fromUs, toUs)
	case "ndjson":
		err = export.Ndjson(loaded.Rec, w, topicPtr, fromUs, toUs)
	default:
		err = export.Csv(loaded.Rec, w, topicPtr, fromUs, toUs)
	}
	if err != nil {
		// Headers already sent; nothing useful left to do.
		_ = err
	}
}
