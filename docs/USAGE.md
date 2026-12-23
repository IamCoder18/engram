# Usage

How to record a run and read it back.

## Contents

- [Recording a run](#recording-a-run)
- [Sensor publishes and `bulkRead`](#sensor-publishes-and-bulkread)
- [Where recordings go](#where-recordings-go)
- [Keeping the directory under control](#keeping-the-directory-under-control)
- [Custom value types](#custom-value-types)
- [Reading a recording](#reading-a-recording)
- [Checking a recording is complete](#checking-a-recording-is-complete)
- [Command line](#command-line)
- [Exporting for other tools](#exporting-for-other-tools)
- [Compressing a recording](#compressing-a-recording)
- [Recording without SafeOpMode](#recording-without-safeopmode)
- [API reference](#api-reference)

---

## Recording a run

Add Engram to your TeamCode build:

```groovy
dependencies {
    implementation 'com.aaravlabs:synapse:0.5.1'
    implementation 'com.aaravlabs:engram-recorder:0.2.0'
}
```

Then wire a session into your OpMode:

```java
import com.aaravlabs.engram.recorder.EngramSession;

public class MyTeleOp extends SafeOpMode {

    private EngramSession engram;

    @Override protected void onSafeInit() {
        // Start recording. Pass `this` so the OpMode class name and, on a
        // device, an Android Context can be found.
        engram = EngramSession.start(this, orchestrator);

        // From here on, use the orchestrator Engram hands back. This is the
        // same instance on Synapse builds that expose the publish-listener
        // hook, and a recording wrapper otherwise — assigning it
        // unconditionally means a Synapse upgrade needs no code change.
        orchestrator = engram.orchestrator();

        SafeDevice<DcMotorEx> intake = safeMap.device(DcMotorEx.class, "intake");
        orchestrator.registerNode("intake", new IntakeNode(orchestrator, intake));
    }

    @Override protected void onSafeStart() {
        engram.markStart();
    }

    @Override protected void onSafeStop() {
        engram.close();   // writes LIFECYCLE_STOP and flushes to disk
    }
}
```

`onSafeStop()` runs before `SafeOpMode.stop()` closes the orchestrator, so the
final events are captured before teardown. `close()` is idempotent and never
throws — a storage failure is reported through `engram.stats()`, not an
exception in your shutdown path.

Engram does **not** close the orchestrator. It does not own it, and closing it
early would break your shutdown ordering.

### Configurable with an annotation

Instead of passing a configuration in code, annotate the OpMode:

```java
@Recorded(label = "TeleOp Drive", flushIntervalMs = 50)
@TeleOp(name = "TeleOp Drive")
public class MyTeleOp extends SafeOpMode { ... }
```

`EngramSession.start(this, orchestrator)` picks the annotation up
automatically. Passing an explicit `RecorderConfig` overrides it.

### Checking what was recorded

```java
RecorderStats stats = engram.stats();
if (!stats.isHealthy()) {
    telemetry.addLine("engram: " + stats.failureMessage());
}
if (stats.unencodableValues() > 0) {
    telemetry.addLine("engram: " + stats.unencodableValues() + " value(s) had no codec");
}
```

A non-zero `unencodableValues()` means a topic was carrying a type Engram had no
encoding for. See [Custom value types](#custom-value-types).

---

## Sensor publishes and `bulkRead`

On Synapse 0.4.1 and later — including the 0.5.1 in the snippet above —
sensor publishes need nothing special. Synapse ships a `PublishListener`
hook inside `OrchestratorImpl.publish()`, Engram detects it automatically,
and every publish is captured, including those made by `bulkRead` callbacks
through the `HardwareView` Synapse binds in `SafeOpMode.init()` before Engram
runs. Write your `bulkRead` the ordinary way:

```java
hardware.bulkRead(50, view -> {
    view.publish("odom/pose", pose);
    view.publish("motor/intake/amps", intake.getCurrent(CurrentUnit.AMPS));
});
```

**On Synapse older than 0.4.1** there is no hook, so Engram falls back to
wrapping the orchestrator. That wrapper sees every publish made *through the
orchestrator* — OpMode hooks, your nodes, `GamepadAdaptor` — but it cannot see
publishes made by `bulkRead` callbacks. Wrap the reader instead, one line per
`bulkRead`:

```java
hardware.bulkRead(50, engram.recording(view -> {
    view.publish("odom/pose", pose);
    view.publish("motor/intake/amps", intake.getCurrent(CurrentUnit.AMPS));
}));
```

`engram.recording(...)` hands your callback a `HardwareView` bound to the
recording orchestrator, so its publishes are captured. When the listener
strategy is active it returns your reader unchanged, so wrapping is safe to
leave in place permanently across a Synapse upgrade.

**Or check at runtime** and branch:

```java
if (engram.isSensorCaptureAutomatic()) {
    hardware.bulkRead(50, reader);   // captured automatically
} else {
    telemetry.addLine("engram: wrap bulkRead readers with engram.recording(...)");
}
```

`isSensorCaptureAutomatic()` reflects the strategy this session actually
attached, so forcing the decorator on a hook-capable Synapse still reports
`false` and still wraps. The reasoning behind the hook is in
[SYNAPSE-INTEGRATION.md](SYNAPSE-INTEGRATION.md).

---

## Where recordings go

`EngramSession` resolves the first writable directory from:

1. `/sdcard/FIRST/engram` — the standard FTC directory, reachable over USB
2. the app's external files directory, reached reflectively through
   `AppUtil.getDefContext()` (needs no runtime permission on any API level; the
   SDK's own `OpMode` has no `Context` accessor, so this is the only route that
   works on a real device)
3. the JVM's `java.io.tmpdir`, which on Android is the app's own cache
   directory — always writable, but **not** USB-visible

Check where it landed, especially on the first run:

```java
telemetry.addLine("engram -> " + engram.file());
if (!engram.location().isUsbVisible()) {
    telemetry.addLine("WARNING: not USB-visible, pull it with adb");
}
```

Filenames look like `MyTeleOp_2026-09-28_144523.engram`.

Which directory was chosen is available for logging:

```java
telemetry.addLine("engram -> " + engram.location().directory()
        + " (" + engram.location().describe() + ")");
```

To write somewhere specific — a test, or a directory you manage — pass the file
directly:

```java
EngramSession session = EngramSession.start(
        "MyTeleOp",                    // label recorded in the header
        new File("/sdcard/match.engram"),
        orchestrator,
        RecorderConfig.defaults(),
        null);                         // strategy: null = auto
```

The recorder's API is built on `java.io.File`, not `java.nio.file`: the FTC SDK
declares `minSdkVersion=24` and `java.nio.file` is API 26, so the latter would
throw `NoClassDefFoundError` on an older Robot Controller. The replay tool is
desktop-only and accepts either a `File` or a `Path`.

---

## Keeping the directory under control

A season of practice fills the Robot Controller's storage. Engram will not
delete anything unless you configure a `RetentionPolicy` — a recorder that
quietly removes files from a robot someone paid to build is a worse surprise
than a full SD card.

```java
import com.aaravlabs.engram.recorder.RetentionPolicy;

EngramSession session = EngramSession.start(this, orchestrator,
        RecorderConfig.builder()
                // 0 for either limit means "no limit of that kind"
                .withRetention(RetentionPolicy.of(256L * 1024 * 1024, 20))
                .withLog(RecorderLog.stderr())
                .build());
```

Or, declaratively:

```java
@Recorded(retentionMaxBytes = 256L * 1024 * 1024, retentionMaxRecordings = 20)
public class MyTeleOp extends SafeOpMode { ... }
```

`RetentionPolicy.of(maxTotalBytes, maxRecordings[, minRetained])` prunes the
oldest `.engram` / `.engram.gz` files until both limits hold:

| Limit | Why |
|-------|-----|
| **max total bytes** | Storage is the real constraint: a 32 GB card shared with the RC app and match logs. |
| **max recording count** | Stops a season of very small recordings from accumulating into a directory listing that takes a while to scan. |

There is deliberately **no maximum age**. `File.lastModified()` is the only
timestamp available, its resolution depends on the FAT32 card, and a wall-clock
policy is the one most likely to delete this morning's practice on the morning
of a competition.

**What it will never delete:**

- the recording currently being written. Pruning skips it explicitly, so a pass
  cannot truncate a live recording;
- anything below `minRetained` (default `1`). An over-tight size limit degrades
  into "kept more than you asked for", not "the robot has no recordings";
- anything that is not a recording — a `.engram.tmp`, a notes file, a
  directory.

**When it runs.** Once before the recording starts, so the new one has room,
and once on a background thread after `close()`, so the directory does not grow
without bound across a season. Neither pass is on the publishing path.

**When it cannot finish.** A file that will not delete is reported through
`engram.lastPruneResult()` and in the log, and the pass stops rather than
deleting a *newer* recording to work around an *older* one that will not go —
which is also the likely outcome, since a refused delete usually means the whole
directory is read-only. Nothing throws, and a prune failure never reaches a
publish or a match.

```java
PruneResult result = engram.lastPruneResult();
if (result != null && !result.isClean()) {
    telemetry.addLine("engram: could not prune " + result.failures());
}
```

---

## Custom value types

Engram encodes the boxed primitives, `String`, `Character`, `Enum`,
`BigInteger`, `BigDecimal`, and `byte[]` with no configuration. Enums are stored
by name, which makes states and modes readable in the replay tool.

Anything else — a `Pose2d`, an `AprilTagDetection`, a custom struct — is recorded
with **empty bytes** and counted in `RecorderStats#unencodableValues()`. The
topic still appears in the recording with its name, type, and timing, so you can
see that it existed and how often it fired. Register a codec to capture the
values:

```java
public final class PoseCodec implements ValueCodec {

    @Override public boolean supports(Class<?> type) {
        return Pose2d.class.isAssignableFrom(type);
    }

    @Override public void encode(Object value, ByteArrayOutputStream out) throws IOException {
        Pose2d p = (Pose2d) value;
        out.write(String.format("%.4f,%.4f,%.4f", p.x, p.y, p.heading)
                .getBytes(StandardCharsets.UTF_8));
    }
}
```

```java
EngramSession session = EngramSession.start(this, orchestrator,
        RecorderConfig.builder().withCodec(new PoseCodec()).build());
```

The replay tool treats custom bytes as opaque and renders them as
`base64:...`. Register a matching decoder there when you build a consumer.

Codecs are consulted only when a topic is first seen, so `supports` is called
once per topic. A codec that throws is reported once and skipped; it can never
take down a run.

There is an opt-in Java-serialization fallback:

```java
RecorderConfig.builder().withJavaSerializationFallback(true).build();
```

It is **off by default**. It bloats files and is brittle across versions. It
only ever writes, never reads, so it is a convenience rather than a safety
issue — see [SECURITY.md](../SECURITY.md).

---

## Reading a recording

Recordings are read by the Go `engram` CLI (see [Command line](#command-line)
below for installing it). There is no published Java reader API any more; the
CLI answers the same questions:

```bash
engram inspect match.engram                       # OpMode, duration, topics, rates, completeness
engram topics  match.engram                       # every topic with its declared type
engram query   match.engram --topic drive/power   # samples, with count/rate/min/max/mean up top
```

To see what a topic did in a window, bound the query; samples come back in time
order, bounds inclusive:

```bash
engram query match.engram --topic drive/power --from 10000000 --to 13000000
```

The newest publish **at or before** a moment is the last sample such a bounded
query returns — the same "latest value" semantics Synapse itself uses.

An unknown topic name is an error (exit 2), not an empty result, so a typo is
not mistaken for "nothing was recorded".

### Browsing recordings on the robot

The recorder also serves the same chart UI from the robot itself at
`http://<robot>:36472/` — pick one or several stored recordings, chart topics
from any of them, export CSV — plus a **Live** mode that streams the run in
progress (the server tails the file being written; nothing is parsed or
polled while nobody is connected). It is **on by default** and costs one
blocked accept thread until a browser connects. Opt out with
`withWebServerPort(0)` / `withWebServerEnabled(false)`, change the port with
`withWebServerPort(<port>)` (`@Recorded(webServerEnabled = false)` /
`@Recorded(webServerPort = <port>)` equivalently). The server is
process-lifetime — closing an OpMode leaves it up so finished runs stay
browsable — and has no authentication, so disable it where the network is
not trusted. `EngramSession.webServer()` returns the running instance (or
null when opted out). A server that fails to start never fails recording.

---

## Checking a recording is complete

A recording that silently lost data looks exactly like one that captured
everything. That is exactly how the `bulkRead` sensor gap hid. `inspect` now
reports completeness:

```
Capture      COMPLETE
Finalized    yes
Declared     4 topics, 4 observed with publishes
             every declared topic has publishes and the run closed cleanly
```

or, for a robot that was killed mid-match:

```
Capture      INCOMPLETE
Finalized    no
Declared     4 topics, 4 observed with publishes
             unfinalized: no LIFECYCLE_STOP: the run was killed, crashed, or lost
             power before it closed
```
### What counts as incomplete

| Code | Means |
|------|-------|
| `unfinalized` | No `LIFECYCLE_STOP`. The recorder writes it immediately before closing the stream, so its absence means the process was killed, crashed, or lost power mid-run. **The strongest signal the format has.** |
| `truncated` | The file ends mid-message, so the tail of the run is gone. |
| `declared-never-published` | A topic's declaration was written but its first publish was not. The recorder queues a declaration immediately before the publish that triggers it, so the only way to see one is a stream that stopped between the two. |
| `undeclared-topic` | Publishes referencing a topic id whose declaration never arrived. The recorder never produces this; a file that does is damaged. |
| `missing-init` | No `LIFECYCLE_INIT`, so there is no time origin. |
| `no-topics` | Nothing was ever declared. |
| `missing-expected-topic` | A topic you named with `--expect-topic` is not in the file. |

### What it cannot detect, and why

**A topic the capture path never saw at all is invisible.** Nothing in the file
records which topics *should* exist, so a `bulkRead` topic that was never
observed is indistinguishable from a robot with no sensors. This is a property
of the wire format, not of the report.

The defence is to say what you expect:

```bash
engram inspect match.engram \
    --expect-topic drive/power \
    --expect-topic sensor/odom-left \
    --expect-topic sensor/odom-right \
    --strict
```

`--strict` exits `3` when the recording is incomplete, so a CI job or a shell
loop can act on it without parsing prose. Without `--strict`, `inspect` still
exits `0` — a crashed recording is data to be read, not an error to be refused.

`engram export --format json` carries the same verdict in a `capture` object, so
a web visualizer does not have to reimplement any of it.

---

## Command line

Install the CLI from this repo (a single static binary — no JRE):

```bash
go install github.com/IamCoder18/engram/engram-cli/cmd/engram@latest
```

Then, with `engram` on your `PATH`:

```bash
engram inspect match.engram                    # summary, completeness, topics, rates
engram inspect match.engram --strict           # exit 3 if anything is missing
engram inspect match.engram --expect-topic sensor/odom-left
engram inspect auto.engram teleop.engram --spark   # several files, plus a sparkline per topic
engram topics  match.engram                    # every topic with its declared type
engram query   match.engram --topic drive/power
engram query   match.engram --topic drive/power --from 0 --to 5000000
engram export  match.engram --format json --out match.json
engram export  match.engram --topic drive/power --format csv --out power.csv
engram play    match.engram --topic drive/power --speed 2.0
engram chart   match.engram --topic drive/power                 # ASCII chart
engram chart   auto.engram teleop.engram --topic drive/power    # same topic, both files, one axis
engram serve   auto.engram teleop.engram                        # web UI at http://127.0.0.1:8080/
```

Times are microseconds since the recording started. `play` streams a topic to
stdout at real-time speed (or faster with `--speed`), which is useful for
eyeballing a run alongside a video.

`chart` draws ASCII line charts. `--topic` is repeatable (comma-separated
lists work too); with several files, the same topic from each file overlays
on one axis, unless `--mode files` (one chart per file) or `--mode panels`
(one chart per file-and-topic) is given. `--normalize` scales each series to
its own min..max, `--align init|start` shifts each file onto a common
lifecycle-relative timeline, and `--width`/`--height` size the plot (width
defaults to `$COLUMNS` or 110). Boolean topics plot as 0/1; a topic with no
numeric values is summarized as a publish-rate sparkline with its last value.

`serve` starts a web UI for one or several recordings (`--addr host:port`,
default `127.0.0.1:8080`). It offers per-file and per-topic selection,
stacked or overlaid canvas charts (by series, by topic across files, or by
file), line/step/points/area rendering, per-series normalization or a fixed
Y range, drag-to-zoom on a shared time window with INIT/START/STOP markers,
a synced crosshair readout, INIT/START timeline alignment, min/max, LTTB or
mean downsampling, dark/light themes, per-series statistics with CSV export
over the visible window, and PNG export per panel. The page and data are
served by the binary itself; there is no authentication, so keep the default
loopback bind unless the network is trusted.

Exit codes: `0` success, `1` unreadable file, `2` bad usage, `3` — from
`inspect --strict` only — the file was read but the recording is incomplete.

---

## Exporting for other tools

`--format json` produces one self-contained document — the shape a web
visualizer should consume:

```json
{
  "formatVersion": 1,
  "opMode": "MyTeleOp",
  "startEpochMs": 1759062000000,
  "initTimeUs": 0, "startTimeUs": 150000, "stopTimeUs": 5010000,
  "truncated": false,
  "capture": { "complete": true, "finalized": true, "declaredTopics": 1, "observedTopics": 1, "problems": [] },
  "topics":  [ { "id": 0, "name": "drive/power", "javaType": "java.lang.Double", "valueType": "VALUE_TYPE_DOUBLE", "publishes": 1800, "unrecorded": 0 } ],
  "samples": [ { "t": 0, "topicId": 0, "topic": "drive/power", "value": 0.0 } ]
}
```

`--format ndjson` writes one event per line for `jq` and streaming consumers.
`--format csv` writes `time_us,topic,value` (or `time_us,value` with
`--topic`) for spreadsheets and plotting tools.

All three honour `--topic`, `--from`, and `--to`.

---

## Compressing a recording

Gzip any recording before moving it off the robot. The replay tool detects the
gzip magic bytes and decompresses transparently, so `.engram.gz` works anywhere
`.engram` does:

```bash
gzip match.engram
engram inspect match.engram.gz
```

Expect roughly 8–10x on a match-length file; gamepad axes change slowly between
frames, which both protobuf and gzip exploit.

---

## Recording without `SafeOpMode`

If you construct the orchestrator yourself, attach manually:

```java
Recorder recorder = Recorder.open(
        Paths.get("/sdcard/match.engram"), "MyOp",
        RecorderConfig.defaults());
recorder.onPublish("topic", value, System.nanoTime());
recorder.recordStart();
// ...
recorder.recordStart();   // no: call recordStop via close()
recorder.close();
```

Or use a session, which handles attachment and detach for you:

```java
EngramSession session = EngramSession.start(this, orchestrator);
Orchestrator bus = session.orchestrator();
// ...
session.close();
```

---

## API reference

Full Javadoc is in the published `-javadoc.jar` artifacts. The entry points:

| Type | Purpose |
|------|---------|
| `EngramSession` | Start, mark start, close. The normal integration point. |
| `Recorder` | The writer, if you want to drive it directly. |
| `RecorderConfig` | Flush interval, buffer depth, codecs, logging. |
| `ValueCodec` | Encode a type Engram has no built-in mapping for. |
| `RecorderStats` | Publishes, drops, unencodable values, bytes, failure. |
| `OutputLocation` | Directory resolution and filename generation. |
| `CaptureStrategies` | Strategy selection; `isPublishListenerAvailable()`. |

Reading and exporting recordings is the Go `engram` CLI in `engram-cli/`
(leaving aside the wire format itself, `engram-proto`); there is no published
Java reader API.
