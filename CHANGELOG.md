# Changelog

All notable changes to Engram are recorded here.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.1.0/),
and this project follows [Semantic Versioning](https://semver.org/spec/v2.0.0.html).

## [Unreleased]

## [0.3.2] — 2026-12-23

### Fixed

**On-robot web server still saturated the RC on large recordings.** The
0.3.1 parser retained a Java object per publish (plus the whole file as
bytes), so a ~30 MB / ~2M-event recording meant hundreds of MB of heap
churn and multi-second GC pauses on the Robot Controller — the dashboard
hung, then the app died (`ERR_EMPTY_RESPONSE`, watchdog thread dump with
`engram-web-client` threads parked in the parser). Reading is now
streaming and retention-free: `RecordingIndex` makes one manual
wire-format pass keeping only per-topic aggregates plus per-topic byte
offsets (or compact columns for gzipped files), series requests seek to
one topic's messages and downsample online into bounded buckets, and
retention is hard-capped per file with a streaming-scan fallback beyond
it, so retained memory is bounded independent of recording size. Also
fixed proto3 default-field handling in the wire scan (absent `topic_id`
is topic 0 — the old code dropped the first topic of every file) and two
UI crashes after switching recordings (`recById` on an unloaded
recording, `setPointerCapture` on a released pointer).

## [0.3.1] — 2026-12-23

### Fixed

**On-robot web server could saturate and crash the Robot Controller
process.** At real Biobuzz publish rates (~4,200 events/s, ~320k events per
match) the server reparsed the whole live file for every series request
(its cache stamp changes on every flush), with several workers doing so
concurrently; on Android an uncaught worker-thread error then takes the
whole app down. Parses are now single-flight coalesced, a growing live
file is served from a snapshot at most 5 s old, the cache is bounded by
total events, all worker/stream failures are contained and logged, and
the corrupt-message tail path no longer recurses. The UI also fetches
series in batches of four (the old unbounded parallelism hit the worker
cap and failed whole refreshes), the Live button now loads the live
recording if the page was opened before the OpMode started, and live
streaming accepts `afterUs` so it need not replay already-plotted history.

## [0.3.0] — 2026-12-23

### Added

**On-robot web server.** `EngramWebServer` serves the recording inspector
from the Robot Controller itself (`http://<robot>:36472/` by default): a
lightweight listing of the recording directory, multi-recording selection
with the same charts/downsampling/CSV export as desktop `engram serve`, and
a Live mode that tails the in-progress recording over Server-Sent Events.
It is on by default (one blocked accept thread until somebody connects,
bounded workers, at most two parsed recordings cached), is process-lifetime
so finished runs stay browsable after an OpMode ends, and never fails a
recording if it cannot start. Opt out with
`RecorderConfig.withWebServerPort(0)` / `withWebServerEnabled(false)` (or
`@Recorded(webServerEnabled = false)`), or move it with
`withWebServerPort(<port>)`. `EngramSession.webServer()` exposes the running
instance, or null when opted out.

## [0.2.0] — 2026-12-23

### Added

**Match-length soak test.** `MatchLengthSoakTest` drives a 150-second run at
roughly 1,150 publishes per second from four threads shaped like a real OpMode
(60 Hz gamepads, a 100 Hz control node, 20 Hz `bulkRead` bursts of ten sensor
values, 5 Hz telemetry), and measures the two claims that were previously only
argued in prose: per-publish latency and whether the recorder accumulates without
bound. It is tagged `soak`, excluded from `test`, and run by
`./gradlew soakTest`; `-Pengram.soak.seconds=N` shortens it. It prints its
measurements and asserts only on invariants that must hold on any machine, plus
one deliberately loose p99 budget — the reasoning is in the class Javadoc.

**Recording retention.** `RetentionPolicy`, configurable through the existing
mechanisms (`RecorderConfig.builder().withRetention(...)` and the `@Recorded`
annotation), bounds how much storage the output directory may hold by deleting the
oldest recordings. Two limits, maximum total bytes and maximum recording count,
with a floor of recordings always kept. It runs before a recording starts and on
a background thread after it ends, never deletes the recording being written,
never touches anything that is not a recording, and degrades to a reported
failure rather than an exception. Off by default: Engram deletes nothing unless
asked. `EngramSession#lastPruneResult()` reports what a pass did.

**Capture completeness in `engram inspect`.** A new `Capture` section reports
whether the recording is actually complete: `unfinalized` (no
`LIFECYCLE_STOP`, i.e. killed mid-run), `truncated`, `declared-never-published`,
`undeclared-topic`, `missing-init`, `no-topics`, and `missing-expected-topic`.
`--expect-topic <name>` (repeatable) asserts topics the caller cares about, and
`--strict` turns an incomplete capture into exit code 3. `engram export
--format json` carries the same verdict in a `capture` object.

**Charts in the terminal and the browser.** `engram chart <file...>` draws
ASCII line charts (per-column min/max envelope) for one or more topics;
given several files, the same topic from each file overlays on one axis, with
`--mode overlay|files|panels`, `--normalize`, `--align init|start`, and
`--width`/`--height` controls. Boolean topics plot as 0/1 and non-numeric
topics as a publish-rate sparkline. `inspect` now accepts several files and
gains `--spark` sparklines. `engram serve <file...>` serves a
dependency-free web UI (`--addr`, default `127.0.0.1:8080`) for inspecting one
or many recordings at once: per-file/per-topic selection, stacked or overlaid
canvas charts, line/step/points/area rendering, normalization and fixed-Y
options, drag-zoom with lifecycle markers, a synced crosshair, timeline
alignment, min/max/LTTB/mean downsampling, themes, per-series statistics
with CSV export, and PNG export.

### Changed

- **Recorder now compiles against Synapse 0.5.1 and uses its `PublishListener`
  hook by default.** Synapse shipped the hook in 0.4.1, closing the
  `bulkRead` sensor-capture gap: publishes through the `HardwareView` Synapse
  binds in `SafeOpMode.init()` are now recorded with no `engram.recording(...)`
  wrap. The reflective attach is unchanged, so a robot still running a
  pre-0.4.1 Synapse falls back to the decorator strategy automatically.
  `EngramSession#isSensorCaptureAutomatic()` now keys off the strategy the
  session actually attached, so forcing the decorator on a hook-capable
  Synapse still wraps `bulkRead` readers instead of silently losing them.
  The test-only stub `PublishListener` interface is gone — tests compile
  against the real Synapse type — and an end-to-end test records a real
  `bulkRead` publish with no wrapping.

- `TopicInfo` gained `isDeclared()`, distinguishing a topic whose declaration the
  file carried from one the reader synthesised out of a publish.
- `inspect` prints a `Capture` block before the topic table. The pre-existing
  truncation `WARNING` line is unchanged, so anything reading that output still
  works, and `inspect` still exits 0 for an incomplete file unless `--strict` is
  passed.
- `Recorder` gained `bufferedEventCount()`, the queue depth the soak uses to
  observe whether the writer is keeping up.
- Retention passes are queued on a single background worker instead of being
  suppressed when one is already running. A suppressed pass is a directory that
  stays over its configured limit with nothing scheduled to come back for it —
  the next session, which on a robot may be the next practice session. Passes
  are still serialised rather than run concurrently, because two passes can
  select the same oldest file and the loser's refused delete would abort it
  early.

### Removed

- **The Java `engram-replay` module.** The desktop CLI is now the Go module in
  `engram-cli/`; install it from this repo with
  `go install github.com/IamCoder18/engram/engram-cli/cmd/engram@latest`.
  The wire format, commands, output, and exit codes are unchanged — the Go
  CLI's output was verified byte-for-byte against the Java CLI (including
  float formatting and truncated/gzipped recordings) before removal — but
  there is no runnable jar and no published Java reader API any more. The
  `com.aaravlabs:engram-replay:0.1.0` artifacts already on Maven Central are
  unaffected; they simply have no successor. Recorder tests now read writer
  output back through a test-only protobuf parser (`RecordedFile`).

### Fixed

- `EngramSession#completedPrunePasses()`. `lastPruneResult()` alone cannot
  distinguish "no pass has finished yet" from "the pass I was waiting for has
  already finished", because the pass after `close()` is dispatched before
  `close()` returns and the background thread often wins that race. A caller
  polling for a newer result could wait forever for a result that had already
  arrived — the retained-recording test failed roughly one run in six for exactly
  that reason, and reported the very result it had been waiting for as the
  symptom.

### Test coverage

- 169 tests, 0 skipped, plus the opt-in soak. (The removed Java replay module
  took its CLI/reader tests with it; the Go CLI was verified against the Java
  CLI's output directly instead — see Removed.)

## [0.1.0] — 2026-09-28

First working release. Records a Synapse OpMode's topic traffic to a compact
protobuf file and reads it back on a desktop for timing analysis.

### Added

**`engram-proto`** — the shared wire format.
- `engram_recording.proto`: `RecordingHeader`, `RecordingEvent`, `TopicDeclaration`,
  `TopicPublish`, `TopicValue`, `LifecycleEvent`.
- Length-delimited message stream, so the recorder can append while recording and
  a truncated file still yields every complete event.
- Topic manifest carried inline as `TopicDeclaration` events rather than in the
  header, which is what keeps the writer streaming.
- `sint32`/`sint64` for integer topics, so small negative values cost one or two
  bytes instead of ten.
- Format version stamped in the header for future evolution.

**`engram-recorder`** — runs on the Android Robot Controller.
- `EngramSession`, the user-facing handle: `start`, `markStart`, `close`.
- `Recorder`, the writer. Publishes are encoded to bytes and queued; a single
  daemon thread drains the queue to disk every 100 ms or every 500 events.
  No serialization or I/O ever happens on the publishing thread.
- `PublishListenerCapture`, which reaches Synapse's `PublishListener` hook
  reflectively and installs a `java.lang.reflect.Proxy`. Nothing references that
  type at compile time, so one Engram build works against Synapse versions both
  before and after the hook exists.
- `DecoratorCapture`, the fallback for Synapse builds without the hook.
- `EngramSession#recording(BulkReader)`, which closes the `bulkRead` gap the
  decorator necessarily has.
- `ValueEncoder` with built-in mappings for the boxed primitives, `String`,
  `Character`, `Enum`, `BigInteger`, `BigDecimal`, and `byte[]`; a `ValueCodec`
  SPI for anything else; an opt-in Java-serialization fallback; per-type warning
  de-duplication.
- `OutputLocation`, which picks a writable directory on the RC without
  compiling against the Android SDK, and reports which one it chose.
- `@Recorded` for declarative configuration.
- `RecorderStats` reporting publishes, drops, unencodable values, bytes written,
  and any stream failure.
- Failure policy: nothing thrown by the recorder propagates into robot control
  flow. Encoding failures record empty bytes and count; stream failures latch and
  drop.

**`engram-replay`** — runs on a desktop. Depends only on `protobuf-java`.
- `EngramRecordingReader` with transparent gzip support and truncation tolerance.
- `EngramRecording` query API: per-topic sample series, point-in-time lookup,
  time-range filtering, publish counts, rates, min/max/mean.
- `JsonExporter`, `NdjsonExporter`, `CsvExporter`.
- `engram` CLI with `inspect`, `topics`, `query`, `export`, and real-time `play`.
- A self-contained runnable jar (`fatJar`).

### Test coverage
- 226 tests, 0 skipped.
- The reflective `PublishListener` attach path is covered by a test-source stub
  of `com.aaravlabs.synapse.PublishListener` plus a real orchestrator class
  declaring the hook, since that path cannot execute against a Synapse build
  that lacks it.
- Strategy selection is tested in both directions, including the partial
  classpath where the interface exists but the orchestrator does not implement
  it -- the case that would otherwise record nothing silently.
- Truncation fixtures append a deliberately partial message rather than slicing
  at an offset, which can land on a message boundary and produce a clean end of
  stream instead of genuine truncation.

### Android compatibility
- The recorder targets the FTC SDK's declared `minSdkVersion=24`. It uses
  `java.io.File` and `java.text.SimpleDateFormat` rather than `java.nio.file`
  and `java.time`, which are API 26 and would throw `NoClassDefFoundError` on an
  API 24/25 device. `NoAndroidApiLeakTest` enforces this by scanning the
  compiled classes.
- `OutputLocation` reaches an Android `Context` through
  `AppUtil.getDefContext()`, because RobotCore's `OpMode` and `OpModeInternal`
  expose no `getContext()`. Verified by inspecting RobotCore 8.0-12.0.
- `OutputLocation#isUsbVisible()` reports whether the chosen directory can be
  pulled off the robot, so a recording that landed in the app's private cache
  says so instead of looking equally fine.

### Design notes
- The recorder module has **no FTC SDK dependency**. The obvious
  `EngramOpMode extends SafeOpMode` base class would force a dependency on
  `org.firstinspires.ftc:RobotCore`, which is published only as an `.aar` and
  pulls in AndroidX. Engram instead exposes a session handle the team wires into
  their own OpMode, which keeps the recorder testable on a plain desktop JVM.
- The `bulkRead` gap is real and documented rather than hidden. See
  [docs/SYNAPSE-INTEGRATION.md](docs/SYNAPSE-INTEGRATION.md).

[Unreleased]: https://github.com/IamCoder18/engram/compare/v0.2.0...HEAD
[0.2.0]: https://github.com/IamCoder18/engram/compare/v0.1.0...v0.2.0
[0.1.0]: https://github.com/IamCoder18/engram/releases/tag/v0.1.0
