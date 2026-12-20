// Package recording is the Go counterpart of the former Java replay reader:
// it loads a .engram recording (length-delimited protobuf, optionally
// gzipped) into an immutable, queryable value. Semantics deliberately match
// the Java reader, including: a file that ends mid-message is read up to the
// last complete event and flagged truncated rather than rejected.
package recording

import (
	"bufio"
	"compress/gzip"
	"errors"
	"fmt"
	"io"
	"math"
	"os"
	"sort"
	"strings"
	"syscall"

	"github.com/IamCoder18/engram/engram-cli/internal/engramproto"
	"google.golang.org/protobuf/proto"
)

// Sample is one publish: microseconds since LIFECYCLE_INIT plus the decoded
// value (float64, float32, int32, int64, bool, string, []byte, or Unrecorded).
type Sample struct {
	TimeUs int64
	Value  any
}

// Unrecorded is the sentinel for a publish whose TopicValue carried no field:
// the recorder had no encoding for the value.
type Unrecorded struct{}

// UnrecordedValue is the one Unrecorded instance stored in samples.
var UnrecordedValue = Unrecorded{}

// IsUnrecorded reports whether v is the unrecorded sentinel.
func IsUnrecorded(v any) bool {
	_, ok := v.(Unrecorded)
	return ok
}

// TopicInfo mirrors the Java TopicInfo.
type TopicInfo struct {
	ID                uint32
	Name              string
	JavaType          string
	DeclaredValueType int32
	PublishCount      int
	FirstTimeUs       int64
	LastTimeUs        int64
	UnrecordedCount   int
	Declared          bool
}

// ValueTypeName returns the proto enum name for a declared value type, as
// Java's enum .name() would; unknown numbers render as UNRECOGNIZED, matching
// protobuf-java's sentinel for unrecognised enum values.
func ValueTypeName(v int32) string {
	switch engramproto.ValueType(v) {
	case engramproto.ValueType_VALUE_TYPE_UNSPECIFIED:
		return "VALUE_TYPE_UNSPECIFIED"
	case engramproto.ValueType_VALUE_TYPE_DOUBLE:
		return "VALUE_TYPE_DOUBLE"
	case engramproto.ValueType_VALUE_TYPE_FLOAT:
		return "VALUE_TYPE_FLOAT"
	case engramproto.ValueType_VALUE_TYPE_INT32:
		return "VALUE_TYPE_INT32"
	case engramproto.ValueType_VALUE_TYPE_INT64:
		return "VALUE_TYPE_INT64"
	case engramproto.ValueType_VALUE_TYPE_BOOL:
		return "VALUE_TYPE_BOOL"
	case engramproto.ValueType_VALUE_TYPE_STRING:
		return "VALUE_TYPE_STRING"
	case engramproto.ValueType_VALUE_TYPE_BYTES:
		return "VALUE_TYPE_BYTES"
	default:
		return "UNRECOGNIZED"
	}
}

// Recording is an immutable, queryable view of one recording file.
type Recording struct {
	opModeName     string
	formatVersion  uint32
	startEpochMs   int64
	topics         []TopicInfo
	byName         map[string]TopicInfo
	knownNames     []string
	series         map[uint32][]Sample
	eventCount     int
	lastEventUs    int64
	hasEvents      bool
	initTimeUs     int64
	startTimeUs    int64
	stopTimeUs     int64
	truncated      bool
	truncationReas string
}

func (r *Recording) OpModeName() string    { return r.opModeName }
func (r *Recording) FormatVersion() uint32 { return r.formatVersion }
func (r *Recording) StartEpochMs() int64   { return r.startEpochMs }
func (r *Recording) Topics() []TopicInfo   { return r.topics }
func (r *Recording) EventCount() int       { return r.eventCount }
func (r *Recording) InitTimeUs() int64     { return r.initTimeUs }
func (r *Recording) StartTimeUs() int64    { return r.startTimeUs }
func (r *Recording) StopTimeUs() int64     { return r.stopTimeUs }
func (r *Recording) IsTruncated() bool     { return r.truncated }
func (r *Recording) TruncationReason() string {
	return r.truncationReas
}

// Topic looks up a topic by name (last declaration with that name wins, as in
// the Java LinkedHashMap build).
func (r *Recording) Topic(name string) (TopicInfo, bool) {
	t, ok := r.byName[name]
	return t, ok
}

// DurationUs mirrors the Java: from START (or INIT) to STOP, else to the last
// event; -1 when there is no usable end point.
func (r *Recording) DurationUs() int64 {
	end := r.stopTimeUs
	if end < 0 {
		if !r.hasEvents {
			end = -1
		} else {
			end = r.lastEventUs
		}
	}
	begin := r.initTimeUs
	if r.startTimeUs >= 0 {
		begin = r.startTimeUs
	}
	if end < 0 || begin < 0 {
		return -1
	}
	return end - begin
}

func (r *Recording) requireTopic(name string) (TopicInfo, error) {
	if t, ok := r.byName[name]; ok {
		return t, nil
	}
	return TopicInfo{}, fmt.Errorf("no such topic in this recording: '%s' (known topics: [%s])",
		name, strings.Join(r.knownNames, ", "))
}

// SamplesByID returns publishes to a topic in [fromUs, toUs], by timestamp.
func (r *Recording) SamplesByID(id uint32, fromUs, toUs int64) []Sample {
	series := r.series[id]
	lo := lowerBound(series, fromUs)
	hi := upperBound(series, toUs)
	if hi < lo {
		hi = lo
	}
	out := make([]Sample, hi-lo)
	copy(out, series[lo:hi])
	return out
}

// SamplesByName is SamplesByID by name; an unknown name is an error.
func (r *Recording) SamplesByName(name string, fromUs, toUs int64) ([]Sample, error) {
	t, err := r.requireTopic(name)
	if err != nil {
		return nil, err
	}
	return r.SamplesByID(t.ID, fromUs, toUs), nil
}

func lowerBound(s []Sample, target int64) int {
	return sort.Search(len(s), func(i int) bool { return s[i].TimeUs >= target })
}

func upperBound(s []Sample, target int64) int {
	return sort.Search(len(s), func(i int) bool { return s[i].TimeUs > target })
}

// TopicStats aggregates one topic over a range; see the Java TopicStats.
type TopicStats struct {
	PublishCount    int
	NumericCount    int
	UnrecordedCount int
	FirstTimeUs     int64
	LastTimeUs      int64
	Min             float64
	Max             float64
	Sum             float64
}

func (s TopicStats) ActiveSpanUs() int64 {
	if s.FirstTimeUs < 0 || s.LastTimeUs < s.FirstTimeUs {
		return 0
	}
	return s.LastTimeUs - s.FirstTimeUs
}

func (s TopicStats) AverageRateHz() float64 {
	span := s.ActiveSpanUs()
	if span <= 0 {
		return 0
	}
	return float64(s.PublishCount) * 1_000_000.0 / float64(span)
}

func (s TopicStats) HasNumeric() bool { return s.NumericCount > 0 }
func (s TopicStats) Mean() float64    { return s.Sum / float64(s.NumericCount) }

// StatsByID computes statistics over [fromUs, toUs].
func (r *Recording) StatsByID(id uint32, fromUs, toUs int64) TopicStats {
	inRange := r.SamplesByID(id, fromUs, toUs)
	st := TopicStats{
		PublishCount: len(inRange),
		FirstTimeUs:  -1,
		LastTimeUs:   -1,
		Min:          math.Inf(1),
		Max:          math.Inf(-1),
	}
	for _, s := range inRange {
		if st.FirstTimeUs < 0 {
			st.FirstTimeUs = s.TimeUs
		}
		st.LastTimeUs = s.TimeUs
		if IsUnrecorded(s.Value) {
			st.UnrecordedCount++
			continue
		}
		if d, ok := asDouble(s.Value); ok {
			st.NumericCount++
			st.Sum += d
			if d < st.Min {
				st.Min = d
			}
			if d > st.Max {
				st.Max = d
			}
		}
	}
	if st.NumericCount == 0 {
		st.Min = math.NaN()
		st.Max = math.NaN()
	}
	return st
}

// AsDouble converts numeric sample values (float/int) to float64. Bool
// values convert to 1/0 via AsBoolFloat.
func AsDouble(v any) (float64, bool) { return asDouble(v) }

// AsBoolFloat converts a bool sample value to 1 or 0.
func AsBoolFloat(v any) (float64, bool) {
	if b, ok := v.(bool); ok {
		if b {
			return 1, true
		}
		return 0, true
	}
	return 0, false
}

func asDouble(v any) (float64, bool) {
	switch n := v.(type) {
	case float64:
		return n, true
	case float32:
		return float64(n), true
	case int32:
		return float64(n), true
	case int64:
		return float64(n), true
	}
	return 0, false
}

// ---- capture report ----

type Finding struct {
	Code    string
	Message string
	Topics  []string
}

type CaptureReport struct {
	Finalized             bool
	Truncated             bool
	TruncationReason      string
	DeclaredTopics        int
	ObservedTopics        int
	Findings              []Finding
	ExpectedTopics        []string
	MissingExpectedTopics []string
}

func (c CaptureReport) IsComplete() bool { return len(c.Findings) == 0 }

// CaptureReportOf mirrors CaptureReport.of in Java.
func (r *Recording) CaptureReportOf(expected []string) CaptureReport {
	var findings []Finding
	finalized := r.stopTimeUs >= 0
	if !finalized {
		findings = append(findings, Finding{
			Code:    "unfinalized",
			Message: "no LIFECYCLE_STOP: the run was killed, crashed, or lost power before it closed",
		})
	}
	if r.truncated {
		findings = append(findings, Finding{
			Code:    "truncated",
			Message: fmt.Sprintf("the file ends mid-message (%s); its tail is missing", r.truncationReas),
		})
	}
	if r.initTimeUs < 0 {
		findings = append(findings, Finding{
			Code:    "missing-init",
			Message: "no LIFECYCLE_INIT: the recording has no time origin",
		})
	}
	var neverPublished, undeclared []string
	declared, observed := 0, 0
	for _, t := range r.topics {
		if t.Declared {
			declared++
		} else {
			undeclared = append(undeclared, t.Name)
		}
		if t.PublishCount > 0 {
			observed++
		} else {
			neverPublished = append(neverPublished, t.Name)
		}
	}
	if len(r.topics) == 0 {
		findings = append(findings, Finding{Code: "no-topics", Message: "no topic was ever declared"})
	}
	if len(neverPublished) > 0 {
		findings = append(findings, Finding{
			Code:    "declared-never-published",
			Message: "declared but never published to, so the stream stopped inside the first publish",
			Topics:  neverPublished,
		})
	}
	if len(undeclared) > 0 {
		findings = append(findings, Finding{
			Code:    "undeclared-topic",
			Message: "published to without a declaration; the file is damaged",
			Topics:  undeclared,
		})
	}
	var missing []string
	for _, name := range expected {
		if _, ok := r.byName[name]; !ok {
			missing = append(missing, name)
		}
	}
	if len(missing) > 0 {
		findings = append(findings, Finding{
			Code:    "missing-expected-topic",
			Message: "expected but absent from the recording",
			Topics:  missing,
		})
	}
	return CaptureReport{
		Finalized:             finalized,
		Truncated:             r.truncated,
		TruncationReason:      r.truncationReas,
		DeclaredTopics:        declared,
		ObservedTopics:        observed,
		Findings:              findings,
		ExpectedTopics:        expected,
		MissingExpectedTopics: missing,
	}
}

// ---- reading ----

// Truncation reasons, spelled as protobuf-java spells its exceptions: the
// Java reader stores "<ExceptionSimpleName>: <message>" and prints it.
const (
	reasonEndedUnexpectedly = "InvalidProtocolBufferException: While parsing a protocol message, the input ended unexpectedly in the middle of a field.  This could mean either that the input has been truncated or that an embedded message misreported its own length."
	reasonInvalidTagZero    = "InvalidProtocolBufferException: Protocol message contained an invalid tag (zero)."
	reasonInvalidWireType   = "InvalidProtocolBufferException: Protocol message tag had invalid wire type."
	reasonEOFZlib           = "EOFException: Unexpected end of ZLIB input stream"
)

// ReadFile reads a recording from a path.
func ReadFile(path string) (*Recording, error) {
	f, err := os.Open(path)
	if err != nil {
		// Java's Files.newInputStream fails with a FileSystemException
		// whose message is just the path; match that for open failures.
		var pe *os.PathError
		if errors.As(err, &pe) {
			return nil, errors.New(path)
		}
		return nil, err
	}
	defer f.Close()
	r, err := ReadStream(f, path)
	if err != nil {
		// Reading a directory fails in Java with IOException
		// "Is a directory"; Go surfaces a PathError wrapping EISDIR.
		if errors.Is(err, syscall.EISDIR) {
			return nil, errors.New("Is a directory")
		}
		return nil, err
	}
	return r, nil
}

type delimOutcome int

const (
	delimOK delimOutcome = iota
	delimCleanEOF
	delimMidVarint
	delimInvalidLength
	delimShortPayload // payload holds the bytes that were present
	delimHardError    // err is set (e.g. corrupt gzip trailer)
)

type delimReader struct {
	r       *bufio.Reader
	isGzip  bool
	outcome delimOutcome
	payload []byte
	err     error
}

// read reads one length-delimited message.
func (d *delimReader) read() {
	d.payload = nil
	d.err = nil
	length, n, outcome, err := d.readLengthVarint()
	d.outcome = outcome
	d.err = err
	if outcome != delimOK {
		return
	}
	if length > 1<<31-1 {
		d.outcome = delimInvalidLength
		return
	}
	buf := make([]byte, length)
	read, rerr := io.ReadFull(d.r, buf)
	if rerr != nil && !errors.Is(rerr, io.ErrUnexpectedEOF) && !errors.Is(rerr, io.EOF) {
		d.outcome = delimHardError
		d.err = rerr
		return
	}
	d.payload = buf[:read]
	if rerr != nil {
		d.outcome = delimShortPayload
		if d.isGzip {
			// A cut gzip stream surfaces as EOFException in Java.
			d.outcome = delimHardError
			d.err = errGzipEOF
		}
		return
	}
	_ = n
}

var errGzipEOF = errors.New(reasonEOFZlib)

func (d *delimReader) readLengthVarint() (uint64, int, delimOutcome, error) {
	var length uint64
	var shift uint
	for i := 0; ; i++ {
		b, err := d.r.ReadByte()
		if err != nil {
			if i == 0 && errors.Is(err, io.EOF) {
				return 0, i, delimCleanEOF, nil
			}
			if errors.Is(err, io.EOF) {
				return 0, i, delimMidVarint, nil
			}
			// gzip truncation surfaces as ErrUnexpectedEOF from flate.
			if d.isGzip && (errors.Is(err, io.ErrUnexpectedEOF) || errors.Is(err, io.EOF)) {
				return 0, i, delimHardError, errGzipEOF
			}
			return 0, i, delimHardError, err
		}
		if i == 10 {
			// More than 10 varint bytes: malformed length.
			return 0, i, delimInvalidLength, nil
		}
		length |= uint64(b&0x7f) << shift
		if b&0x80 == 0 {
			return length, i + 1, delimOK, nil
		}
		shift += 7
	}
}

// ReadStream reads a recording from r. source is used in error messages.
func ReadStream(in io.Reader, source string) (*Recording, error) {
	br, isGzip := maybeGunzip(in)
	d := &delimReader{r: br, isGzip: isGzip}

	// Header.
	d.read()
	switch d.outcome {
	case delimCleanEOF:
		return nil, fmt.Errorf("not a valid engram recording (%s): the file is empty", source)
	case delimHardError:
		if errors.Is(d.err, errGzipEOF) {
			return nil, headerUnreadable(source)
		}
		return nil, d.err
	case delimMidVarint, delimInvalidLength:
		return nil, headerUnreadable(source)
	}
	header := &engramproto.RecordingHeader{}
	if err := proto.Unmarshal(d.payload, header); err != nil {
		if d.outcome == delimShortPayload && !isGzip {
			// Java's streaming parser accepts a header cut at a field
			// boundary; so do we.
			p2 := &engramproto.RecordingHeader{}
			if err2 := proto.Unmarshal(d.payload, p2); err2 == nil {
				header = p2
				return finishEvents(d, header, source)
			}
		}
		return nil, headerUnreadable(source)
	}
	return finishEvents(d, header, source)
}

func headerUnreadable(source string) error {
	return fmt.Errorf("not a valid engram recording (%s): the file is empty or its header is unreadable", source)
}

func finishEvents(d *delimReader, header *engramproto.RecordingHeader, source string) (*Recording, error) {

	var events []*engramproto.RecordingEvent
	truncated := false
	reason := ""
events:
	for {
		d.read()
		switch d.outcome {
		case delimOK:
			ev := &engramproto.RecordingEvent{}
			if err := proto.Unmarshal(d.payload, ev); err != nil {
				truncated = true
				reason = reasonForInvalid(d.payload)
				break events
			}
			events = append(events, ev)
		case delimCleanEOF:
			break events
		case delimShortPayload:
			ev := &engramproto.RecordingEvent{}
			if err := proto.Unmarshal(d.payload, ev); err == nil {
				// Cut at a field boundary: Java's delimited parser
				// accepts the partial message, then sees clean EOF.
				events = append(events, ev)
				break events
			}
			truncated = true
			reason = reasonForInvalid(d.payload)
			break events
		case delimMidVarint:
			truncated = true
			reason = reasonEndedUnexpectedly
			break events
		case delimInvalidLength:
			truncated = true
			reason = reasonEndedUnexpectedly
			break events
		case delimHardError:
			if errors.Is(d.err, errGzipEOF) {
				truncated = true
				reason = reasonEOFZlib
				break events
			}
			return nil, d.err
		}
	}
	return build(header, events, truncated, reason), nil
}

// reasonForInvalid mirrors what protobuf-java's streaming parser reports for
// the first defect it meets in a damaged tail.
func reasonForInvalid(payload []byte) string {
	if scanInvalidZero(payload) {
		return reasonInvalidTagZero
	}
	if scanInvalidWire(payload) {
		return reasonInvalidWireType
	}
	return reasonEndedUnexpectedly
}

func consumeVarint(b []byte) (uint64, int, bool) {
	var v uint64
	var shift uint
	for i := 0; i < len(b) && i < 10; i++ {
		v |= uint64(b[i]&0x7f) << shift
		if b[i]&0x80 == 0 {
			return v, i + 1, true
		}
		shift += 7
	}
	return 0, 0, false
}

// scanFields walks wire-format fields; it reports (zeroTag, badWire). It
// stops silently at the first field it cannot fully walk (truncation).
func scanFields(b []byte) (bool, bool) {
	for len(b) > 0 {
		tag, n, ok := consumeVarint(b)
		if !ok {
			return false, false
		}
		b = b[n:]
		if tag == 0 {
			return true, false
		}
		switch tag & 7 {
		case 0:
			_, n2, ok := consumeVarint(b)
			if !ok {
				return false, false
			}
			b = b[n2:]
		case 1:
			if len(b) < 8 {
				return false, false
			}
			b = b[8:]
		case 5:
			if len(b) < 4 {
				return false, false
			}
			b = b[4:]
		case 2:
			l, n2, ok := consumeVarint(b)
			if !ok {
				return false, false
			}
			b = b[n2:]
			if uint64(len(b)) < l {
				return false, false
			}
			b = b[l:]
		default:
			return false, true
		}
	}
	return false, false
}

func scanInvalidZero(b []byte) bool { z, _ := scanFields(b); return z }
func scanInvalidWire(b []byte) bool { _, w := scanFields(b); return w }

func maybeGunzip(in io.Reader) (*bufio.Reader, bool) {
	br, ok := in.(*bufio.Reader)
	if !ok {
		br = bufio.NewReaderSize(in, 64*1024)
	}
	peek, err := br.Peek(2)
	if err == nil && len(peek) == 2 && peek[0] == 0x1f && peek[1] == 0x8b {
		gz, gerr := gzip.NewReader(br)
		if gerr == nil {
			return bufio.NewReaderSize(gz, 64*1024), true
		}
		// Corrupt gzip header: hand back a reader that yields the error
		// where Java's GZIPInputStream constructor would have thrown.
		return bufio.NewReaderSize(&errReader{err: gerr}, 64*1024), true
	}
	return br, false
}

type errReader struct{ err error }

func (e *errReader) Read([]byte) (int, error) { return 0, e.err }

func build(header *engramproto.RecordingHeader, events []*engramproto.RecordingEvent,
	truncated bool, reason string) *Recording {

	r := &Recording{
		opModeName:     header.GetOpmodeName(),
		formatVersion:  header.GetFormatVersion(),
		startEpochMs:   header.GetStartEpochMs(),
		byName:         make(map[string]TopicInfo),
		series:         make(map[uint32][]Sample),
		initTimeUs:     -1,
		startTimeUs:    -1,
		stopTimeUs:     -1,
		truncated:      truncated,
		truncationReas: reason,
		eventCount:     len(events),
	}
	if len(events) > 0 {
		r.hasEvents = true
		r.lastEventUs = int64(events[len(events)-1].GetRelTimeUs())
	}

	declarations := make(map[uint32]*engramproto.TopicDeclaration)
	perTopic := make(map[uint32][]Sample)
	for _, e := range events {
		t := int64(e.GetRelTimeUs())
		switch ev := e.GetEvent().(type) {
		case *engramproto.RecordingEvent_Lifecycle:
			switch ev.Lifecycle.GetType() {
			case engramproto.LifecycleEvent_LIFECYCLE_INIT:
				r.initTimeUs = t
			case engramproto.LifecycleEvent_LIFECYCLE_START:
				r.startTimeUs = t
			case engramproto.LifecycleEvent_LIFECYCLE_STOP:
				r.stopTimeUs = t
			}
		case *engramproto.RecordingEvent_TopicDeclaration:
			declarations[ev.TopicDeclaration.GetTopicId()] = ev.TopicDeclaration
		case *engramproto.RecordingEvent_Publish:
			id := ev.Publish.GetTopicId()
			perTopic[id] = append(perTopic[id], Sample{TimeUs: t, Value: Decode(ev.Publish.GetValue())})
		}
	}

	for id, samples := range perTopic {
		sort.SliceStable(samples, func(i, j int) bool { return samples[i].TimeUs < samples[j].TimeUs })
		perTopic[id] = samples
		r.series[id] = samples
	}

	idSet := make(map[uint32]bool)
	for id := range declarations {
		idSet[id] = true
	}
	for id := range perTopic {
		idSet[id] = true
	}
	ids := make([]uint32, 0, len(idSet))
	for id := range idSet {
		ids = append(ids, id)
	}
	sort.Slice(ids, func(i, j int) bool { return ids[i] < ids[j] })

	for _, id := range ids {
		d, hasDecl := declarations[id]
		series, hasSeries := perTopic[id]
		name := "topic-" + uitoa(uint64(id))
		javaType := "unknown"
		var valueType int32 = int32(engramproto.ValueType_VALUE_TYPE_UNSPECIFIED)
		if hasDecl {
			name = d.GetName()
			javaType = d.GetJavaType()
			valueType = int32(d.GetValueType())
		}
		count := len(series)
		first, last := int64(-1), int64(-1)
		unrecorded := 0
		if hasSeries && count > 0 {
			first = series[0].TimeUs
			last = series[count-1].TimeUs
			for _, s := range series {
				if IsUnrecorded(s.Value) {
					unrecorded++
				}
			}
		}
		info := TopicInfo{
			ID: id, Name: name, JavaType: javaType, DeclaredValueType: valueType,
			PublishCount: count, FirstTimeUs: first, LastTimeUs: last,
			UnrecordedCount: unrecorded, Declared: hasDecl,
		}
		r.topics = append(r.topics, info)
		if _, seen := r.byName[name]; !seen {
			r.knownNames = append(r.knownNames, name)
		}
		r.byName[name] = info
	}
	return r
}

func uitoa(v uint64) string {
	if v == 0 {
		return "0"
	}
	var buf [20]byte
	i := len(buf)
	for v > 0 {
		i--
		buf[i] = byte('0' + v%10)
		v /= 10
	}
	return string(buf[i:])
}
