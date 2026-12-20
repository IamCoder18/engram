// Package cli is a Go port of the former Java replay command line
// (com.aaravlabs.engram.replay.cli.Main): same commands, same output, same
// exit codes (0 ok, 1 unreadable, 2 usage, 3 incomplete under --strict,
// 130 interrupted during play).
package cli

import (
	"bufio"
	"errors"
	"fmt"
	"io"
	"math"
	"os"
	"os/signal"
	"strconv"
	"strings"
	"syscall"
	"time"

	"github.com/IamCoder18/engram/engram-cli/internal/export"
	"github.com/IamCoder18/engram/engram-cli/internal/javfmt"
	"github.com/IamCoder18/engram/engram-cli/internal/recording"
)

const (
	ExitOK          = 0
	ExitUnreadable  = 1
	ExitUsage       = 2
	ExitIncomplete  = 3
	ExitInterrupted = 130
)

const usage = "engram — read and inspect Synapse recordings\n" +
	"\n" +
	"USAGE\n" +
	"  engram <command> <file.engram> [options]\n" +
	"\n" +
	"COMMANDS\n" +
	"  inspect <file>                       Summary: OpMode, duration, topic count, per-topic rates\n" +
	"  topics <file>                        List every topic with its type and publish count\n" +
	"  query <file> --topic <name>          Print one topic's samples, or a time range of them\n" +
	"  export <file> --format <fmt>         Write the recording as json, ndjson, or csv\n" +
	"  play <file> --topic <name>           Stream a topic to stdout at (or faster than) real time\n" +
	"\n" +
	"OPTIONS\n" +
	"  --topic <name>    Restrict to one topic\n" +
	"  --expect-topic <name>  Assert this topic is in the recording (inspect, repeatable)\n" +
	"  --strict          inspect exits 3 if the recording is incomplete\n" +
	"  --from <micros>   Range start, microseconds since recording start (inclusive)\n" +
	"  --to <micros>     Range end, microseconds since recording start (inclusive)\n" +
	"  --format <fmt>    json | ndjson | csv   (export only, default json)\n" +
	"  --out <file>      Write to a file instead of stdout\n" +
	"  --speed <x>       Playback rate multiplier (play only, default 1.0)\n" +
	"  -h, --help        Show this help\n" +
	"\n" +
	"NOTES\n" +
	"  Gzipped recordings are read transparently.\n" +
	"  A recording that ends mid-message is reported as truncated; the\n" +
	"  data before the truncation is still queried normally.\n" +
	"\n" +
	"  inspect reports whether the capture was COMPLETE. A file with no\n" +
	"  LIFECYCLE_STOP was killed mid-run. A topic the capture path never\n" +
	"  saw cannot be detected from the file alone, so pass\n" +
	"  --expect-topic to assert the ones you care about."

var knownCommands = map[string]bool{
	"inspect": true, "topics": true, "query": true, "export": true, "play": true,
}

const (
	fromStart = 0
	toEnd     = math.MaxInt64
)

// Run executes one command and returns the process exit code.
//
// Interrupted play exits 130 silently: that is what the Java CLI observably
// does (HotSpot handles SIGINT itself and exits 128+2 without reaching the
// InterruptedException handler in Main.run), verified against the jar.
func Run(args []string, out, err io.Writer) int {
	code, interrupted := runGuarded(args, out, err)
	if interrupted {
		return ExitInterrupted
	}
	return code
}

func runGuarded(args []string, out, err io.Writer) (int, bool) {
	if len(args) == 0 || isHelp(args[0]) {
		fmt.Fprintln(out, usage)
		if len(args) == 0 {
			return ExitUsage, false
		}
		return ExitOK, false
	}
	command := args[0]
	if !knownCommands[command] {
		fmt.Fprintf(err, "error: unknown command '%s'\n", command)
		fmt.Fprintln(err)
		fmt.Fprintln(err, usage)
		return ExitUsage, false
	}

	opts, perr := parseOptions(args, 1)
	if perr != nil {
		fmt.Fprintf(err, "error: %s\n", perr.Error())
		return ExitUsage, false
	}
	if len(opts.positional) == 0 {
		fmt.Fprintf(err, "error: '%s' needs a recording file\n", command)
		fmt.Fprintln(err)
		fmt.Fprintln(err, usage)
		return ExitUsage, false
	}
	path := opts.positional[0]

	rec, rerr := recording.ReadFile(path)
	if rerr != nil {
		fmt.Fprintf(err, "error: cannot read '%s': %s\n", path, rerr.Error())
		return ExitUnreadable, false
	}

	switch command {
	case "inspect":
		return inspect(rec, opts, out), false
	case "topics":
		topics(rec, opts, out)
		return ExitOK, false
	case "query":
		return query(rec, opts, out, err), false
	case "export":
		return exportCmd(rec, opts, out, err), false
	default: // play
		return play(rec, opts, out, err)
	}
}

func isHelp(arg string) bool {
	return arg == "-h" || arg == "--help" || arg == "help"
}

// ---- commands ----

func inspect(r *recording.Recording, opts *options, out io.Writer) int {
	report := r.CaptureReportOf(opts.expectTopics)

	fmt.Fprintf(out, "OpMode       %s\n", r.OpModeName())
	fmt.Fprintf(out, "Format       v%d\n", r.FormatVersion())
	fmt.Fprintf(out, "Started      %s\n", epochToLocal(r.StartEpochMs()))
	fmt.Fprintf(out, "Duration     %s\n", formatDuration(r.DurationUs()))
	fmt.Fprintf(out, "Events       %d\n", r.EventCount())
	fmt.Fprintf(out, "Topics       %d\n", len(r.Topics()))
	if r.InitTimeUs() >= 0 {
		fmt.Fprintf(out, "init at      %s\n", formatMicros(r.InitTimeUs()))
	}
	if r.StartTimeUs() >= 0 {
		fmt.Fprintf(out, "start at     %s\n", formatMicros(r.StartTimeUs()))
	}
	if r.StopTimeUs() >= 0 {
		fmt.Fprintf(out, "stop at      %s\n", formatMicros(r.StopTimeUs()))
	}

	fmt.Fprintln(out)
	printCapture(report, out)

	if len(r.Topics()) > 0 {
		fmt.Fprintln(out)
		fmt.Fprintf(out, "%-32s %-24s %8s %10s %s\n", "TOPIC", "TYPE", "PUBLISHES", "RATE (Hz)", "RANGE")
		for _, t := range r.Topics() {
			s := r.StatsByID(t.ID, fromStart, toEnd)
			rangeStr := "-"
			if s.HasNumeric() {
				rangeStr = fmt.Sprintf("%s .. %s", javfmt.FormatG(s.Min, 4), javfmt.FormatG(s.Max, 4))
			}
			fmt.Fprintf(out, "%-32s %-24s %8d %10s %s\n",
				t.Name, shortType(t.JavaType), t.PublishCount, javfmt.FormatF(s.AverageRateHz(), 2), rangeStr)
			if t.UnrecordedCount > 0 {
				fmt.Fprintf(out, "%-32s %d value(s) had no registered codec\n", "", t.UnrecordedCount)
			}
		}
	}

	if opts.strict && !report.IsComplete() {
		return ExitIncomplete
	}
	return ExitOK
}

func printCapture(report recording.CaptureReport, out io.Writer) {
	complete := "INCOMPLETE"
	if report.IsComplete() {
		complete = "COMPLETE"
	}
	finalized := "no"
	if report.Finalized {
		finalized = "yes"
	}
	fmt.Fprintf(out, "Capture      %s\n", complete)
	fmt.Fprintf(out, "Finalized    %s\n", finalized)
	fmt.Fprintf(out, "Declared     %d topics, %d observed with publishes\n",
		report.DeclaredTopics, report.ObservedTopics)
	if len(report.ExpectedTopics) > 0 {
		fmt.Fprintf(out, "Expected     %d named, %d missing\n",
			len(report.ExpectedTopics), len(report.MissingExpectedTopics))
	}
	for _, f := range report.Findings {
		fmt.Fprintf(out, "             %s: %s\n", f.Code, f.Message)
		if len(f.Topics) > 0 {
			fmt.Fprintf(out, "             %s\n", strings.Join(f.Topics, ", "))
		}
	}
	if report.IsComplete() {
		fmt.Fprintln(out, "             every declared topic has publishes and the run closed cleanly")
	}
	if report.Truncated {
		fmt.Fprintf(out, "WARNING      file is truncated (%s);\n", report.TruncationReason)
		fmt.Fprintln(out, "             the robot likely died before its final flush")
	}
}

func topics(r *recording.Recording, opts *options, out io.Writer) {
	if opts.topic != nil {
		if _, ok := r.Topic(*opts.topic); !ok {
			fmt.Fprintf(out, "(no topic named '%s')\n", *opts.topic)
			return
		}
	}
	fmt.Fprintf(out, "%5s  %-32s %-28s %-12s %8s\n", "ID", "NAME", "JAVA TYPE", "ENC AS", "PUBLISHES")
	for _, t := range r.Topics() {
		if opts.topic != nil && t.Name != *opts.topic {
			continue
		}
		fmt.Fprintf(out, "%5d  %-32s %-28s %-12s %8d\n",
			t.ID, t.Name, shortType(t.JavaType),
			shortEnum(recording.ValueTypeName(t.DeclaredValueType)), t.PublishCount)
	}
}

func query(r *recording.Recording, opts *options, out, err io.Writer) int {
	if opts.topic == nil {
		fmt.Fprintln(err, "error: query needs --topic <name>")
		return ExitUsage
	}
	samples, serr := r.SamplesByName(*opts.topic, opts.from, opts.to)
	if serr != nil {
		fmt.Fprintf(err, "error: %s\n", serr.Error())
		return ExitUsage
	}
	if len(samples) == 0 {
		fmt.Fprintf(out, "(no samples for '%s' in the requested range)\n", *opts.topic)
		return ExitOK
	}
	info, _ := r.Topic(*opts.topic)
	stats := r.StatsByID(info.ID, opts.from, opts.to)
	suffix := ""
	if stats.HasNumeric() {
		suffix = fmt.Sprintf(", min %s, max %s, mean %s",
			javfmt.FormatG(stats.Min, 6), javfmt.FormatG(stats.Max, 6), javfmt.FormatG(stats.Mean(), 6))
	}
	fmt.Fprintf(out, "%s: %d sample(s), rate %s Hz%s\n",
		*opts.topic, len(samples), javfmt.FormatF(stats.AverageRateHz(), 2), suffix)
	fmt.Fprintln(out)
	fmt.Fprintf(out, "%14s  %s\n", "TIME (us)", "VALUE")
	for _, s := range samples {
		fmt.Fprintf(out, "%14d  %s\n", s.TimeUs, recording.ToText(s.Value))
	}
	return ExitOK
}

func exportCmd(r *recording.Recording, opts *options, out, err io.Writer) int {
	format := "json"
	if opts.format != nil {
		format = strings.ToLower(*opts.format)
	}
	switch format {
	case "json", "ndjson", "csv":
	default:
		fmt.Fprintf(err, "error: unknown --format '%s' (expected json, ndjson, or csv)\n", *opts.format)
		return ExitUsage
	}

	var w io.Writer
	var f *os.File
	var bw *bufio.Writer
	if opts.out == nil {
		bw = bufio.NewWriterSize(out, 64*1024)
		w = bw
	} else {
		var ferr error
		f, ferr = os.Create(*opts.out)
		if ferr != nil {
			// Java's Files.newBufferedWriter reports the path alone
			// (FileSystemException), or "<path>: Is a directory".
			msg := ferr.Error()
			var pe *os.PathError
			if errors.As(ferr, &pe) {
				if errors.Is(ferr, syscall.EISDIR) {
					msg = *opts.out + ": Is a directory"
				} else {
					msg = *opts.out
				}
			}
			fmt.Fprintf(err, "error: %s\n", msg)
			return ExitUnreadable
		}
		defer f.Close()
		bw = bufio.NewWriter(f)
		w = bw
	}

	var xerr error
	switch format {
	case "json":
		xerr = export.Json(r, w, opts.topic, opts.from, opts.to)
	case "ndjson":
		xerr = export.Ndjson(r, w, opts.topic, opts.from, opts.to)
	default:
		xerr = export.Csv(r, w, opts.topic, opts.from, opts.to)
	}
	if xerr == nil {
		xerr = bw.Flush()
	} else {
		// Java's try-with-resources still flushes/closes the writer; a
		// close failure there does not mask the exporter's error.
		_ = bw.Flush()
	}
	if xerr != nil {
		var ue export.UsageError
		if errors.As(xerr, &ue) {
			fmt.Fprintf(err, "error: %s\n", ue.Error())
			return ExitUsage
		}
		fmt.Fprintf(err, "error: %s\n", xerr.Error())
		return ExitUnreadable
	}
	if f != nil {
		if cerr := f.Close(); cerr != nil {
			fmt.Fprintf(err, "error: %s\n", cerr.Error())
			return ExitUnreadable
		}
	}
	if opts.out != nil {
		fmt.Fprintf(err, "wrote %s to %s\n", format, *opts.out)
	}
	return ExitOK
}

func play(r *recording.Recording, opts *options, out, err io.Writer) (int, bool) {
	if opts.topic == nil {
		fmt.Fprintln(err, "error: play needs --topic <name>")
		return ExitUsage, false
	}
	samples, serr := r.SamplesByName(*opts.topic, opts.from, opts.to)
	if serr != nil {
		fmt.Fprintf(err, "error: %s\n", serr.Error())
		return ExitUsage, false
	}
	if len(samples) == 0 {
		fmt.Fprintf(out, "(no samples for '%s')\n", *opts.topic)
		return ExitOK, false
	}

	sigCh := make(chan os.Signal, 1)
	signal.Notify(sigCh, os.Interrupt)
	defer signal.Stop(sigCh)

	start := time.Now()
	first := samples[0].TimeUs
	for _, s := range samples {
		targetMicros := s.TimeUs - first
		elapsedMicros := time.Since(start).Microseconds()
		waitMicros := javaLongCast(float64(targetMicros)/opts.speed) - elapsedMicros
		if waitMicros > 0 {
			if sleepInterrupted(waitMicros, sigCh) {
				return 0, true
			}
		}
		fmt.Fprintf(out, "%14d  %s\n", s.TimeUs, recording.ToText(s.Value))
	}
	return ExitOK, false
}

// sleepInterrupted sleeps for micros microseconds; it reports true when
// interrupted (Ctrl-C), mirroring Thread.sleep's InterruptedException.
func sleepInterrupted(micros int64, sigCh chan os.Signal) bool {
	for micros > 0 {
		chunk := micros
		const maxChunk = 60_000_000 // 60 s in micros; keeps Duration in range
		if chunk > maxChunk {
			chunk = maxChunk
		}
		timer := time.NewTimer(time.Duration(chunk) * time.Microsecond)
		select {
		case <-sigCh:
			timer.Stop()
			return true
		case <-timer.C:
		}
		micros -= chunk
	}
	return false
}

// javaLongCast is Java's narrowing double-to-long conversion: NaN -> 0,
// saturating at the int64 bounds.
func javaLongCast(d float64) int64 {
	if math.IsNaN(d) {
		return 0
	}
	if d >= 9223372036854775807.0 {
		return math.MaxInt64
	}
	if d <= -9223372036854775808.0 {
		return math.MinInt64
	}
	return int64(d)
}

// ---- helpers ----

func shortType(javaType string) string {
	// Java checks null only (synthesized topics carry "unknown" from the
	// reader); an empty declared type renders as itself.
	if dot := strings.LastIndex(javaType, "."); dot >= 0 {
		return javaType[dot+1:]
	}
	return javaType
}

func shortEnum(name string) string {
	if u := strings.LastIndex(name, "_"); u >= 0 {
		return name[u+1:]
	}
	return name
}

func formatMicros(micros int64) string {
	return javfmt.FormatF(float64(micros)/1_000_000.0, 3) + " s"
}

func formatDuration(micros int64) string {
	if micros < 0 {
		return "unknown"
	}
	seconds := float64(micros) / 1_000_000.0
	if seconds < 60 {
		return javfmt.FormatF(seconds, 3) + " s"
	}
	minutes := int64(seconds / 60)
	return fmt.Sprintf("%d m %s s", minutes, javfmt.FormatF(seconds-float64(minutes)*60, 2))
}

func epochToLocal(epochMs int64) string {
	if epochMs <= 0 {
		return "unknown"
	}
	return time.UnixMilli(epochMs).In(time.Local).Format("2006-01-02 15:04:05")
}

// ---- option parsing ----

type options struct {
	positional   []string
	topic        *string
	from         int64
	to           int64
	format       *string
	out          *string
	speed        float64
	expectTopics []string
	strict       bool
}

func parseOptions(args []string, start int) (*options, error) {
	o := &options{from: fromStart, to: toEnd, speed: 1.0}
	i := start
	next := func(flag string) (string, error) {
		i++
		if i >= len(args) {
			return "", fmt.Errorf("%s needs a value", flag)
		}
		return args[i], nil
	}
	for ; i < len(args); i++ {
		a := args[i]
		switch a {
		case "--topic":
			v, err := next("--topic")
			if err != nil {
				return nil, err
			}
			o.topic = &v
		case "--expect-topic":
			v, err := next("--expect-topic")
			if err != nil {
				return nil, err
			}
			o.expectTopics = append(o.expectTopics, v)
		case "--strict":
			o.strict = true
		case "--from":
			v, err := next("--from")
			if err != nil {
				return nil, err
			}
			n, err := parseLong(v, "--from")
			if err != nil {
				return nil, err
			}
			o.from = n
		case "--to":
			v, err := next("--to")
			if err != nil {
				return nil, err
			}
			n, err := parseLong(v, "--to")
			if err != nil {
				return nil, err
			}
			o.to = n
		case "--format":
			v, err := next("--format")
			if err != nil {
				return nil, err
			}
			o.format = &v
		case "--out":
			v, err := next("--out")
			if err != nil {
				return nil, err
			}
			o.out = &v
		case "--speed":
			v, err := next("--speed")
			if err != nil {
				return nil, err
			}
			d, err := parseDouble(v, "--speed")
			if err != nil {
				return nil, err
			}
			if d <= 0 {
				return nil, errors.New("--speed must be > 0")
			}
			o.speed = d
		default:
			if strings.HasPrefix(a, "-") {
				return nil, fmt.Errorf("unknown option '%s'", a)
			}
			o.positional = append(o.positional, a)
		}
	}
	return o, nil
}

func parseLong(raw, flag string) (int64, error) {
	n, err := strconv.ParseInt(strings.TrimSpace(raw), 10, 64)
	if err != nil {
		return 0, fmt.Errorf("%s expects a whole number, got '%s'", flag, raw)
	}
	return n, nil
}

func parseDouble(raw, flag string) (float64, error) {
	t := strings.TrimSpace(raw)
	d, err := strconv.ParseFloat(t, 64)
	if err != nil {
		// Java's Double.parseDouble also accepts a trailing d/D/f/F suffix.
		if len(t) > 1 && strings.ContainsRune("dDfF", rune(t[len(t)-1])) {
			if d2, err2 := strconv.ParseFloat(t[:len(t)-1], 64); err2 == nil {
				return d2, nil
			}
		}
		return 0, fmt.Errorf("%s expects a number, got '%s'", flag, raw)
	}
	return d, nil
}
