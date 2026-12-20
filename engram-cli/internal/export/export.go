// Package export writes recordings as JSON, NDJSON, or CSV, byte-for-byte
// matching the former Java replay exporters.
package export

import (
	"fmt"
	"io"
	"sort"
	"strconv"
	"strings"

	"github.com/IamCoder18/engram/engram-cli/internal/javfmt"
	"github.com/IamCoder18/engram/engram-cli/internal/recording"
)

// UsageError is the equivalent of Java's IllegalArgumentException from an
// exporter: the CLI reports it as exit code 2.
type UsageError struct{ Msg string }

func (e UsageError) Error() string { return e.Msg }

func checkTopic(r *recording.Recording, topicFilter *string) error {
	if topicFilter != nil {
		if _, ok := r.Topic(*topicFilter); !ok {
			return UsageError{fmt.Sprintf("no such topic: '%s'", *topicFilter)}
		}
	}
	return nil
}

func write(w io.Writer, s string) error {
	_, err := io.WriteString(w, s)
	return err
}

// Quote renders s as a JSON string literal, as the Java Json.quote does.
func Quote(raw string) string {
	var b strings.Builder
	b.Grow(len(raw) + 2)
	b.WriteByte('"')
	for _, c := range raw {
		switch c {
		case '"':
			b.WriteString("\\\"")
		case '\\':
			b.WriteString("\\\\")
		case '\n':
			b.WriteString("\\n")
		case '\r':
			b.WriteString("\\r")
		case '\t':
			b.WriteString("\\t")
		case '\b':
			b.WriteString("\\b")
		case '\f':
			b.WriteString("\\f")
		default:
			if c < 0x20 {
				fmt.Fprintf(&b, "\\u%04x", c)
			} else {
				b.WriteRune(c)
			}
		}
	}
	b.WriteByte('"')
	return b.String()
}

func jsonNumberLong(v int64) string { return strconv.FormatInt(v, 10) }

// renderValue renders a sample value as JSON, as JsonExporter.render does.
func renderValue(v any) string {
	if recording.IsUnrecorded(v) {
		return "null"
	}
	switch t := v.(type) {
	case string:
		return Quote(t)
	case []byte:
		return Quote(recording.ToText(t))
	case float64:
		return javfmt.JsonNumber(t)
	case float32:
		return javfmt.JsonNumber(float64(t))
	case int32:
		return strconv.FormatInt(int64(t), 10)
	case int64:
		return strconv.FormatInt(t, 10)
	case bool:
		return strconv.FormatBool(t)
	default:
		return Quote(recording.ToText(v))
	}
}

func topicAllowed(t recording.TopicInfo, filter *string) bool {
	return filter == nil || t.Name == *filter
}

// Json writes the whole recording as one JSON document.
func Json(r *recording.Recording, out io.Writer, topicFilter *string, fromUs, toUs int64) error {
	if err := checkTopic(r, topicFilter); err != nil {
		return err
	}
	if err := write(out, "{\n"); err != nil {
		return err
	}
	if err := write(out, "  \"formatVersion\": "+jsonNumberLong(int64(r.FormatVersion()))+",\n"); err != nil {
		return err
	}
	if err := write(out, "  \"opMode\": "+Quote(r.OpModeName())+",\n"); err != nil {
		return err
	}
	if err := write(out, "  \"startEpochMs\": "+jsonNumberLong(r.StartEpochMs())+",\n"); err != nil {
		return err
	}
	if err := write(out, "  \"initTimeUs\": "+jsonNumberLong(r.InitTimeUs())+",\n"); err != nil {
		return err
	}
	if err := write(out, "  \"startTimeUs\": "+jsonNumberLong(r.StartTimeUs())+",\n"); err != nil {
		return err
	}
	if err := write(out, "  \"stopTimeUs\": "+jsonNumberLong(r.StopTimeUs())+",\n"); err != nil {
		return err
	}
	if err := write(out, "  \"durationUs\": "+jsonNumberLong(r.DurationUs())+",\n"); err != nil {
		return err
	}
	if err := write(out, "  \"truncated\": "+strconv.FormatBool(r.IsTruncated())); err != nil {
		return err
	}
	if r.IsTruncated() {
		if err := write(out, ",\n  \"truncationReason\": "+Quote(r.TruncationReason())); err != nil {
			return err
		}
	}
	if err := write(out, ",\n"); err != nil {
		return err
	}

	capture := r.CaptureReportOf(nil)
	if err := write(out, "  \"capture\": {\"complete\": "+strconv.FormatBool(capture.IsComplete())+
		", \"finalized\": "+strconv.FormatBool(capture.Finalized)+
		", \"declaredTopics\": "+jsonNumberLong(int64(capture.DeclaredTopics))+
		", \"observedTopics\": "+jsonNumberLong(int64(capture.ObservedTopics))+
		", \"problems\": ["); err != nil {
		return err
	}
	firstProblem := true
	for _, f := range capture.Findings {
		if err := write(out, map[bool]string{true: "\n", false: ",\n"}[firstProblem]); err != nil {
			return err
		}
		firstProblem = false
		if err := write(out, "    {\"code\": "+Quote(f.Code)+", \"message\": "+Quote(f.Message)+", \"topics\": ["); err != nil {
			return err
		}
		for i, topic := range f.Topics {
			if i > 0 {
				if err := write(out, ", "); err != nil {
					return err
				}
			}
			if err := write(out, Quote(topic)); err != nil {
				return err
			}
		}
		if err := write(out, "]}"); err != nil {
			return err
		}
	}
	if err := write(out, map[bool]string{true: "]},\n", false: "\n  ]},\n"}[firstProblem]); err != nil {
		return err
	}

	if err := write(out, "  \"topics\": ["); err != nil {
		return err
	}
	first := true
	for _, t := range r.Topics() {
		if !topicAllowed(t, topicFilter) {
			continue
		}
		if err := write(out, map[bool]string{true: "\n", false: ",\n"}[first]); err != nil {
			return err
		}
		first = false
		if err := write(out, "    {\"id\": "+jsonNumberLong(int64(t.ID))+
			", \"name\": "+Quote(t.Name)+
			", \"javaType\": "+Quote(t.JavaType)+
			", \"valueType\": "+Quote(recording.ValueTypeName(t.DeclaredValueType))+
			", \"publishes\": "+jsonNumberLong(int64(t.PublishCount))+
			", \"unrecorded\": "+jsonNumberLong(int64(t.UnrecordedCount))+
			"}"); err != nil {
			return err
		}
	}
	if err := write(out, map[bool]string{true: "],\n", false: "\n  ],\n"}[first]); err != nil {
		return err
	}

	if err := write(out, "  \"samples\": ["); err != nil {
		return err
	}
	first = true
	for _, t := range r.Topics() {
		if !topicAllowed(t, topicFilter) {
			continue
		}
		for _, s := range r.SamplesByID(t.ID, fromUs, toUs) {
			if err := write(out, map[bool]string{true: "\n", false: ",\n"}[first]); err != nil {
				return err
			}
			first = false
			if err := write(out, "    {\"t\": "+jsonNumberLong(s.TimeUs)+
				", \"topicId\": "+jsonNumberLong(int64(t.ID))+
				", \"topic\": "+Quote(t.Name)+
				", \"value\": "+renderValue(s.Value)+"}"); err != nil {
				return err
			}
		}
	}
	if err := write(out, map[bool]string{true: "]\n", false: "\n  ]\n"}[first]); err != nil {
		return err
	}
	return write(out, "}\n")
}

// Ndjson writes one JSON object per line.
func Ndjson(r *recording.Recording, out io.Writer, topicFilter *string, fromUs, toUs int64) error {
	if err := checkTopic(r, topicFilter); err != nil {
		return err
	}
	if err := write(out, "{\"kind\":\"header\",\"formatVersion\":"+jsonNumberLong(int64(r.FormatVersion()))+
		",\"opMode\":"+Quote(r.OpModeName())+
		",\"startEpochMs\":"+jsonNumberLong(r.StartEpochMs())+
		",\"initTimeUs\":"+jsonNumberLong(r.InitTimeUs())+
		",\"startTimeUs\":"+jsonNumberLong(r.StartTimeUs())+
		",\"stopTimeUs\":"+jsonNumberLong(r.StopTimeUs())+
		",\"truncated\":"+strconv.FormatBool(r.IsTruncated())+
		"}\n"); err != nil {
		return err
	}
	for _, t := range r.Topics() {
		if !topicAllowed(t, topicFilter) {
			continue
		}
		if err := write(out, "{\"kind\":\"topic\",\"id\":"+jsonNumberLong(int64(t.ID))+
			",\"name\":"+Quote(t.Name)+
			",\"javaType\":"+Quote(t.JavaType)+
			",\"valueType\":"+Quote(recording.ValueTypeName(t.DeclaredValueType))+
			",\"publishes\":"+jsonNumberLong(int64(t.PublishCount))+
			",\"unrecorded\":"+jsonNumberLong(int64(t.UnrecordedCount))+
			"}\n"); err != nil {
			return err
		}
	}
	lifecycle := []struct {
		name string
		t    int64
	}{
		{"LIFECYCLE_INIT", r.InitTimeUs()},
		{"LIFECYCLE_START", r.StartTimeUs()},
		{"LIFECYCLE_STOP", r.StopTimeUs()},
	}
	for _, l := range lifecycle {
		if l.t >= 0 {
			if err := write(out, "{\"kind\":\"lifecycle\",\"type\":"+Quote(l.name)+
				",\"t\":"+jsonNumberLong(l.t)+"}\n"); err != nil {
				return err
			}
		}
	}
	for _, t := range r.Topics() {
		if !topicAllowed(t, topicFilter) {
			continue
		}
		for _, s := range r.SamplesByID(t.ID, fromUs, toUs) {
			if err := write(out, "{\"kind\":\"sample\",\"t\":"+jsonNumberLong(s.TimeUs)+
				",\"topicId\":"+jsonNumberLong(int64(t.ID))+
				",\"topic\":"+Quote(t.Name)+
				",\"value\":"+renderValue(s.Value)+"}\n"); err != nil {
				return err
			}
		}
	}
	return nil
}

// Csv writes samples as CSV.
func Csv(r *recording.Recording, out io.Writer, topicFilter *string, fromUs, toUs int64) error {
	if err := checkTopic(r, topicFilter); err != nil {
		return err
	}
	single := topicFilter != nil
	if single {
		if err := write(out, "time_us,value\n"); err != nil {
			return err
		}
		samples, err := r.SamplesByName(*topicFilter, fromUs, toUs)
		if err != nil {
			// Unreachable: checkTopic already verified presence.
			return UsageError{err.Error()}
		}
		for _, s := range samples {
			if err := write(out, strconv.FormatInt(s.TimeUs, 10)+","+csvFieldForSample(s)+"\n"); err != nil {
				return err
			}
		}
		return nil
	}
	if err := write(out, "time_us,topic,value\n"); err != nil {
		return err
	}
	type merged struct {
		timeUs int64
		topic  string
		sample recording.Sample
	}
	var all []merged
	for _, t := range r.Topics() {
		for _, s := range r.SamplesByID(t.ID, fromUs, toUs) {
			all = append(all, merged{s.TimeUs, t.Name, s})
		}
	}
	sort.SliceStable(all, func(i, j int) bool {
		if all[i].timeUs != all[j].timeUs {
			return all[i].timeUs < all[j].timeUs
		}
		return all[i].topic < all[j].topic
	})
	for _, m := range all {
		if err := write(out, strconv.FormatInt(m.timeUs, 10)+","+csvField(m.topic)+","+csvFieldForSample(m.sample)+"\n"); err != nil {
			return err
		}
	}
	return nil
}

func csvFieldForSample(s recording.Sample) string {
	v := s.Value
	if recording.IsUnrecorded(v) {
		return ""
	}
	switch t := v.(type) {
	case []byte:
		return csvField(recording.ToText(t))
	case string:
		return csvField(t)
	case float64:
		return javfmt.JsonNumber(t)
	case float32:
		return javfmt.JsonNumber(float64(t))
	case int32:
		return strconv.FormatInt(int64(t), 10)
	case int64:
		return strconv.FormatInt(t, 10)
	case bool:
		return strconv.FormatBool(t)
	default:
		return recording.ToText(v)
	}
}

func csvField(raw string) string {
	if !strings.ContainsAny(raw, ",\"\n\r") {
		return raw
	}
	return "\"" + strings.ReplaceAll(raw, "\"", "\"\"") + "\""
}
