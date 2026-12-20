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
	"path/filepath"
	"strconv"
	"strings"
	"syscall"
	"time"

	"github.com/IamCoder18/engram/engram-cli/internal/chart"
	"github.com/IamCoder18/engram/engram-cli/internal/export"
	"github.com/IamCoder18/engram/engram-cli/internal/javfmt"
	"github.com/IamCoder18/engram/engram-cli/internal/recording"
	"github.com/IamCoder18/engram/engram-cli/internal/webui"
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
	"  engram chart <file1> [file2 ...]     ASCII charts (multiple files overlay by topic)\n" +
	"  engram serve <file1> [file2 ...]     Web UI for inspecting one or many recordings\n" +
	"\n" +
	"COMMANDS\n" +
	"  inspect <file> [file2 ...]           Summary per file, optionally with --spark sparklines\n" +
	"  topics <file>                        List every topic with its type and publish count\n" +
	"  query <file> --topic <name>          Print one topic's samples, or a time range of them\n" +
	"  export <file> --format <fmt>         Write the recording as json, ndjson, or csv\n" +
	"  play <file> --topic <name>           Stream a topic to stdout at (or faster than) real time\n" +
	"  chart <file...>                      ASCII line charts; files overlay topic-by-topic\n" +
	"  serve <file...>                      Interactive web UI (charts, compare files, zoom, export)\n" +
	"\n" +
	"OPTIONS\n" +
	"  --topic <name>    Restrict to one topic (chart/serve: repeatable, comma lists ok)\n" +
	"  --expect-topic <name>  Assert this topic is in the recording (inspect, repeatable)\n" +
	"  --strict          inspect exits 3 if the recording is incomplete\n" +
	"  --from <micros>   Range start, microseconds since recording start (inclusive)\n" +
	"  --to <micros>     Range end, microseconds since recording start (inclusive)\n" +
	"  --format <fmt>    json | ndjson | csv   (export only, default json)\n" +
	"  --out <file>      Write to a file instead of stdout\n" +
	"  --speed <x>       Playback rate multiplier (play only, default 1.0)\n" +
	"  --width <n>       Chart width in columns (chart, default: $COLUMNS or 110)\n" +
	"  --height <n>      Chart height in rows (chart, default 18)\n" +
	"  --normalize       Scale each series to its own min..max (chart)\n" +
	"  --mode <m>        chart layout: overlay (by topic) | files | panels (default overlay)\n" +
	"  --align <m>       chart time origin: none | init | start (default none)\n" +
	"  --spark           Add a sparkline column (inspect)\n" +
	"  --addr <host:port>  Listen address for serve (default 127.0.0.1:8080)\n" +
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
	"chart": true, "plot": true, "serve": true, "web": true, "ui": true,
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
	// chart/serve/inspect accept several files and load them themselves so
	// one unreadable file is reported by name in context.
	switch command {
	case "chart", "plot":
		return chartCmd(opts, out, err), false
	case "serve", "web", "ui":
		return serveCmd(opts, out, err), false
	case "inspect":
		return inspectMany(opts, out, err), false
	}

	path := opts.positional[0]

	rec, rerr := recording.ReadFile(path)
	if rerr != nil {
		fmt.Fprintf(err, "error: cannot read '%s': %s\n", path, rerr.Error())
		return ExitUnreadable, false
	}

	switch command {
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
			if opts.spark {
				fmt.Fprintf(out, "    %-28s %s\n", "", sparkForTopic(r, t))
			}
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

// ---- inspect (multiple files) / chart / serve ----

func loadAll(paths []string, err io.Writer) ([]*recording.Recording, int) {
	recs := make([]*recording.Recording, 0, len(paths))
	for _, path := range paths {
		r, rerr := recording.ReadFile(path)
		if rerr != nil {
			fmt.Fprintf(err, "error: cannot read '%s': %s\n", path, rerr.Error())
			return nil, ExitUnreadable
		}
		recs = append(recs, r)
	}
	return recs, ExitOK
}

func inspectMany(opts *options, out, err io.Writer) int {
	recs, code := loadAll(opts.positional, err)
	if code != ExitOK {
		return code
	}
	exit := ExitOK
	for i, r := range recs {
		if len(recs) > 1 {
			if i > 0 {
				fmt.Fprintln(out)
			}
			fmt.Fprintf(out, "=== %s ===\n", opts.positional[i])
		}
		if c := inspect(r, opts, out); c != ExitOK {
			exit = c
		}
	}
	return exit
}

// sparkForTopic returns a value sparkline, or a publish-rate sparkline for
// topics without numeric values.
func sparkForTopic(r *recording.Recording, t recording.TopicInfo) string {
	samples := r.SamplesByID(t.ID, fromStart, toEnd)
	pts, times := numericPoints(samples, 0)
	if len(pts) > 0 {
		s := chart.Sparkline(pts, 48)
		return s
	}
	for _, s := range samples {
		times = append(times, s.TimeUs)
	}
	if len(times) > 0 {
		return chart.RateSparkline(times, 48) + " (publish rate)"
	}
	return "(no samples)"
}

// numericPoints extracts plottable points, shifting time by shiftUs.
// Bool topics plot as 0/1. Non-numeric samples are skipped.
func numericPoints(samples []recording.Sample, shiftUs int64) ([]chart.Point, []int64) {
	pts := make([]chart.Point, 0, len(samples))
	var times []int64
	for _, s := range samples {
		times = append(times, s.TimeUs)
		if v, ok := recording.AsDouble(s.Value); ok {
			pts = append(pts, chart.Point{T: s.TimeUs - shiftUs, V: v})
		} else if v, ok := recording.AsBoolFloat(s.Value); ok {
			pts = append(pts, chart.Point{T: s.TimeUs - shiftUs, V: v})
		}
	}
	return pts, times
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
		if r.InitTimeUs() >= 0 {
			return r.InitTimeUs()
		}
	}
	return 0
}

func terminalWidth(def int) int {
	if v := strings.TrimSpace(os.Getenv("COLUMNS")); v != "" {
		if n, err := strconv.Atoi(v); err == nil && n > 0 {
			return n
		}
	}
	return def
}

func chartOptions(opts *options, title string) chart.Options {
	w := opts.width
	if w <= 0 {
		w = terminalWidth(110)
	}
	co := chart.Options{
		Title:     title,
		Width:     w,
		Height:    opts.height,
		Normalize: opts.normalize,
	}
	if opts.from > fromStart {
		co.XMin, co.XMinSet = opts.from, true
	}
	if opts.to != toEnd {
		co.XMax, co.XMaxSet = opts.to, true
	}
	return co
}

func chartCmd(opts *options, out, err io.Writer) int {
	mode := "overlay"
	if opts.mode != nil {
		mode = strings.ToLower(*opts.mode)
	}
	switch mode {
	case "overlay", "files", "panels":
	default:
		fmt.Fprintf(err, "error: unknown --mode '%s' (expected overlay, files, or panels)\n", *opts.mode)
		return ExitUsage
	}
	align := "none"
	if opts.align != nil {
		align = strings.ToLower(*opts.align)
	}
	switch align {
	case "none", "init", "start":
	default:
		fmt.Fprintf(err, "error: unknown --align '%s' (expected none, init, or start)\n", *opts.align)
		return ExitUsage
	}
	recs, code := loadAll(opts.positional, err)
	if code != ExitOK {
		return code
	}
	labels := make([]string, len(recs))
	for i := range recs {
		labels[i] = filepath.Base(opts.positional[i])
	}
	// Selected topic names, in first-seen order across files.
	var topicNames []string
	seen := map[string]bool{}
	addName := func(n string) {
		if !seen[n] {
			seen[n] = true
			topicNames = append(topicNames, n)
		}
	}
	if len(opts.topics) > 0 {
		for _, n := range opts.topics {
			addName(n)
		}
	} else {
		for _, r := range recs {
			for _, t := range r.Topics() {
				addName(t.Name)
			}
		}
	}
	seriesOf := func(fi int, name string) (chart.Series, string) {
		r := recs[fi]
		info, ok := r.Topic(name)
		if !ok {
			return chart.Series{}, ""
		}
		shift := alignShift(r, align)
		samples := r.SamplesByID(info.ID, opts.from, opts.to)
		pts, times := numericPoints(samples, shift)
		label := filepath.Base(opts.positional[fi])
		if len(recs) > 1 {
			label += " " + name
		} else {
			label = name
		}
		_ = times
		return chart.Series{Label: label, Points: pts}, name
	}

	printNonNumeric := func(fi int, name string, printed *bool) {
		r := recs[fi]
		info, ok := r.Topic(name)
		if !ok {
			return
		}
		samples := r.SamplesByID(info.ID, opts.from, opts.to)
		pts, times := numericPoints(samples, 0)
		if len(pts) > 0 || len(samples) == 0 {
			return
		}
		if !*printed {
			fmt.Fprintln(out)
			*printed = true
		}
		fmt.Fprintf(out, "%s (%s): %d non-numeric sample(s)\n", name, labels[fi], len(samples))
		fmt.Fprintf(out, "  publish rate %s\n", chart.RateSparkline(times, 60))
		last := samples[len(samples)-1]
		fmt.Fprintf(out, "  last at %s us: %s\n", strconv.FormatInt(last.TimeUs, 10), recording.ToText(last.Value))
		_ = info
	}

	switch mode {
	case "overlay":
		for _, name := range topicNames {
			var series []chart.Series
			for fi := range recs {
				if s, _ := seriesOf(fi, name); len(s.Points) > 0 {
					series = append(series, s)
				}
			}
			if len(series) == 0 {
				printed := false
				for fi := range recs {
					printNonNumeric(fi, name, &printed)
				}
				if !printed {
					fmt.Fprintf(out, "%s (no samples / unknown topic in these files)\n\n", name)
				}
				continue
			}
			fmt.Fprintln(out, chart.Render(series, chartOptions(opts, name)))
			fmt.Fprintln(out)
		}
	case "files":
		for fi, r := range recs {
			var series []chart.Series
			for _, name := range topicNames {
				if s, _ := seriesOf(fi, name); len(s.Points) > 0 {
					series = append(series, s)
				}
			}
			if len(series) == 0 {
				fmt.Fprintf(out, "%s (no numeric samples)\n\n", labels[fi])
				continue
			}
			fmt.Fprintln(out, chart.Render(series, chartOptions(opts, labels[fi]+" ("+r.OpModeName()+")")))
			fmt.Fprintln(out)
		}
	case "panels":
		for fi := range recs {
			for _, name := range topicNames {
				s, _ := seriesOf(fi, name)
				if len(s.Points) == 0 {
					printed := false
					printNonNumeric(fi, name, &printed)
					continue
				}
				title := name
				if len(recs) > 1 {
					title = labels[fi] + " " + name
				}
				fmt.Fprintln(out, chart.Render([]chart.Series{s}, chartOptions(opts, title)))
				fmt.Fprintln(out)
			}
		}
	}
	return ExitOK
}

func serveCmd(opts *options, out, err io.Writer) int {
	addr := "127.0.0.1:8080"
	if opts.addr != nil {
		addr = *opts.addr
	}
	recs, code := loadAll(opts.positional, err)
	if code != ExitOK {
		return code
	}
	loaded := make([]webui.Loaded, len(recs))
	for i, r := range recs {
		loaded[i] = webui.Loaded{Label: filepath.Base(opts.positional[i]), Path: opts.positional[i], Rec: r}
	}
	srv := webui.New(loaded)
	ln, lerr := srv.Listen(addr)
	if lerr != nil {
		fmt.Fprintf(err, "error: cannot listen on %s: %s\n", addr, lerr.Error())
		return ExitUnreadable
	}
	fmt.Fprintf(out, "engram web UI: http://%s/  (%d recording(s))\n", listenDisplay(addr), len(recs))
	for _, l := range loaded {
		fmt.Fprintf(out, "  %s — %s, %d topic(s)\n", l.Label, l.Rec.OpModeName(), len(l.Rec.Topics()))
	}
	fmt.Fprintln(out, "Ctrl-C to stop.")
	if serr := srv.Serve(ln); serr != nil {
		fmt.Fprintf(err, "error: serve: %s\n", serr.Error())
		return ExitUnreadable
	}
	return ExitOK
}

func listenDisplay(addr string) string {
	if strings.HasPrefix(addr, ":") {
		return "127.0.0.1" + addr
	}
	if strings.HasPrefix(addr, "0.0.0.0:") {
		return "127.0.0.1" + addr[len("0.0.0.0"):]
	}
	return addr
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
	topic        *string // first --topic (single-topic commands)
	topics       []string
	from         int64
	to           int64
	format       *string
	out          *string
	speed        float64
	expectTopics []string
	strict       bool
	width        int
	height       int
	normalize    bool
	spark        bool
	mode         *string
	align        *string
	addr         *string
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
			if o.topic == nil {
				vv := v
				o.topic = &vv
			}
			for _, part := range strings.Split(v, ",") {
				if part = strings.TrimSpace(part); part != "" {
					o.topics = append(o.topics, part)
				}
			}
		case "--width":
			v, err := next("--width")
			if err != nil {
				return nil, err
			}
			n, err := strconv.Atoi(v)
			if err != nil || n <= 0 {
				return nil, fmt.Errorf("--width expects a positive whole number, got '%s'", v)
			}
			o.width = n
		case "--height":
			v, err := next("--height")
			if err != nil {
				return nil, err
			}
			n, err := strconv.Atoi(v)
			if err != nil || n <= 0 {
				return nil, fmt.Errorf("--height expects a positive whole number, got '%s'", v)
			}
			o.height = n
		case "--normalize":
			o.normalize = true
		case "--spark":
			o.spark = true
		case "--mode":
			v, err := next("--mode")
			if err != nil {
				return nil, err
			}
			o.mode = &v
		case "--align":
			v, err := next("--align")
			if err != nil {
				return nil, err
			}
			o.align = &v
		case "--addr":
			v, err := next("--addr")
			if err != nil {
				return nil, err
			}
			o.addr = &v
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
