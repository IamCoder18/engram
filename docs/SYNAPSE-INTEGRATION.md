# Synapse Integration

Engram is a **separate project** that depends on Synapse. It cannot change
Synapse internals. This records what that constraint costs, because the answer
shaped the whole design.

## Summary

| Problem | Severity | Resolution |
|---------|----------|------------|
| `bulkRead` sensor publishes bypass any orchestrator wrapper | Real gap on Synapse < 0.4.1 | Fixed in Synapse 0.4.1 by the `PublishListener` hook (see "The real fix" below), which `engram-recorder` now compiles against (0.5.1). The decorator strategy and `EngramSession#recording(BulkReader)` remain as the fallback for older Synapse builds at runtime |
| `SafeOpMode.init()` is `final` | Blocking | Solved without touching Synapse, via a session handle |
| FTC SDK is `.aar`-only and drags in AndroidX | Blocking | Solved by not depending on the SDK at all |
| `hardware` facade is bound before any Engram code runs | Same as #1 | See below |
| `OpMode` exposes no Android `Context` | Silent misbehaviour | Resolved via `AppUtil.getDefContext()` |

---

## Problem 1: `bulkRead` escapes any wrapper

### Why it matters

`bulkRead` is the documented way to get sensor data onto the bus:

```java
hw.bulkRead(50, view -> {
    view.publish("motor/intake/amps", intake.getCurrent(CurrentUnit.AMPS));
    view.publish("odom/pose", pose);
});
```

Sensor topics are the highest-value data in a recording. Losing them makes Engram
much less useful.

### Why a decorator cannot capture them

Tracing Synapse 0.4.0:

1. `SafeOpMode.init()` (SafeOpMode.java:75-81), in order:
   - `orchestrator = FtcOrchestrator.create();`
   - `hardware = orchestrator.hardware();` ← **bound here, before user code**
   - `safeMap = new SafeHardwareMap(hardwareMap, hardware);`
   - `onSafeInit();`

2. `OrchestratorImpl.hardware()` (OrchestratorImpl.java:450-451) returns
   `new HardwareActions(this)` — bound to the **concrete** `OrchestratorImpl`,
   not the interface.

3. `HardwareActions` is `public final`, and its field is
   `private final OrchestratorImpl orchestrator` (HardwareActions.java:43). It
   cannot be substituted — not by inheritance (final), not by constructor (takes
   the concrete type).

4. `OrchestratorImpl.scheduleHardwareBulkRead()` (OrchestratorImpl.java:437-438)
   constructs `new HardwareView(this)` — again the real orchestrator.

5. `HardwareView.publish()` (HardwareView.java:30) calls
   `orchestrator.publish(...)` on that real instance.

So reassigning the OpMode's `orchestrator` field to a wrapper does nothing for
sensor traffic. The `hardware` facade was built in `init()` and stored in a
`final` field. **Every `bulkRead` publish escapes recording.**

### What a decorator does capture

- `orchestrator.publish(...)` from `onSafeLoop()` / `onSafeStart()` / etc.
- publishes from any `Node` constructed with the wrapped orchestrator
- `GamepadAdaptor.attach(orchestrator, ...)`

So gamepad and node output are covered; sensor reads are not.

### The workaround

`HardwareView`'s constructor is public and it binds to whichever orchestrator it
is given. So Engram hands the callback a view over the *recording* orchestrator:

```java
public BulkReader recording(BulkReader reader) {
    if (isSensorCaptureAutomatic()) {
        return reader;   // listener hook already covers this
    }
    HardwareView recordingView = new HardwareView(effectiveOrchestrator);
    return view -> reader.read(recordingView);
}
```

Usage:

```java
hardware.bulkRead(50, engram.recording(view -> {
    view.publish("odom/pose", pose);
}));
```

`EngramSessionTest` asserts both halves of this: a view over the original
orchestrator is *not* recorded, and one from `recording(...)` *is*.

### The real fix (shipped in Synapse 0.4.1)

Implemented in Synapse as proposed here — `PublishListener` plus
`Orchestrator#addPublishListener`/`removePublishListener` as `default`
methods, invoked at the top of `OrchestratorImpl.publish()`. The shipped
version additionally iterates a stable snapshot of the listener list and
rethrows only `OutOfMemoryError` from a listener; every other throwable is
contained and logged. Engram needed no code change to pick it up, only the
`synapseVersion` bump in `gradle.properties` (now 0.5.1).

One choke point covers everything: `OrchestratorImpl.publish()`
(OrchestratorImpl.java:201). A listener invoked there sees every publish,
including `bulkRead`, because `HardwareView` routes through the same method.

Synapse already has the precedent — `LogSink` is a pluggable extension point on
`Orchestrator`. The proposed addition:

```java
// new: com/aaravlabs/synapse/PublishListener.java

package com.aaravlabs.synapse;

/**
 * Notified synchronously on every publish, before subscriber dispatch.
 * Intended for diagnostics: recording, metrics, tracing. Listeners run on
 * the publishing thread and must not block.
 */
@FunctionalInterface
public interface PublishListener {
    void onPublish(String topicName, Object value, long timestampNanos);
}
```

```java
// Orchestrator.java — default methods keep this source- and
// binary-compatible for every existing implementor.

default void addPublishListener(PublishListener listener) {
    throw new UnsupportedOperationException("publish listeners not supported");
}

default void removePublishListener(PublishListener listener) {
    // no-op
}
```

```java
// OrchestratorImpl.java

private final List<PublishListener> publishListeners = new CopyOnWriteArrayList<>();

@Override public void addPublishListener(PublishListener listener) {
    if (listener != null) publishListeners.add(listener);
}

@Override public void removePublishListener(PublishListener listener) {
    if (listener != null) publishListeners.remove(listener);
}
```

Inserted at the top of `publish()`, right after the `closed` guard and the null
check:

```java
public <T> void publish(String topicName, T value) {
    if (closed) { /* ... */ return; }
    if (value == null) { throw new IllegalArgumentException(...); }

    if (!publishListeners.isEmpty()) {
        long now = System.nanoTime();
        for (PublishListener listener : publishListeners) {
            try {
                listener.onPublish(topicName, value, now);
            } catch (Throwable t) {
                log.error(name, "publish listener threw", t);
            }
        }
    }

    // ... existing type-check / recordLatest / dispatch ...
}
```

Properties of that change:

- Purely additive. `default` methods break no existing implementor.
- One call site, so nothing can route around it.
- `CopyOnWriteArrayList` iteration is lock-free, and the `isEmpty()` guard means
  zero cost when no recorder is attached.
- A throwing listener is caught and logged, so instrumentation can never break
  the robot.
- The timestamp is taken once at the top of `publish()`, so it reflects when the
  publish was requested rather than after dispatch work.

Cost: about 25 lines, no API breakage, no behaviour change when unused.

**Engram was already written against this.** `PublishListenerCapture` resolves
the hook reflectively at attach time, so adding it to Synapse and bumping the
version in `gradle.properties` switched the strategy with no Engram code change
and no team code change — which is exactly what happened for 0.4.1. The
reflection stays: it is what lets one Engram build fall back to the decorator
on a robot still running an older Synapse.

---

## Problem 2: `SafeOpMode.init()` is `final`

`init()` is `public final void init()` (SafeOpMode.java:75), so a subclass cannot
intercept orchestrator creation. Engram does not need to: the surrounding hooks
are overridable.

`EngramSession` is a plain handle the team wires into their own OpMode:

```java
@Override protected void onSafeInit() {
    engram = EngramSession.start(this, orchestrator);
    orchestrator = engram.orchestrator();
    // ... existing setup ...
}

@Override protected void onSafeStart() { engram.markStart(); }
@Override protected void onSafeStop()  { engram.close(); }
```

This works because `onSafeInit()` is called as the **last** statement of
`init()` (SafeOpMode.java:80) — so recording is attached before any node is
registered or any `bulkRead` is scheduled — and `onSafeStop()` runs **before**
`orchestrator.close()` in `stop()` (SafeOpMode.java:102-103), so the final events
are captured before teardown.

The cost is one extra field and one renamed method in each recorded OpMode. That
was a deliberate trade, and it is what let the recorder drop the FTC SDK
dependency entirely.

---

## Problem 3: the FTC SDK is an `.aar`

The obvious shape — `EngramOpMode extends SafeOpMode` — needs the FTC SDK on
the compile classpath, because `SafeOpMode` extends the SDK's `OpMode`.

`org.firstinspires.ftc:RobotCore` is published to Maven Central as an **`.aar`**,
not a jar, and its POM depends on `androidx.appcompat`, which lives on Google's
Maven repo. A `java-library` module cannot consume an `.aar` without the Android
plugin, and adding that plugin to a build that only needs a compile-time class is
a large cost.

Synapse itself works around this with `libs/ftc-sdk-stub.jar`. Engram avoids the
problem instead: nothing in `engram-recorder` references `OpMode`, `SafeOpMode`,
`HardwareMap`, or any `android.*` type. The recorder's dependency list is
`engram-proto` plus Synapse, and its tests run on a desktop JVM against a real
`Orchestrator`.

If a base class is ever wanted, it can be added in a separate optional module
that carries the SDK dependency, without contaminating the recorder.

---

## Problem 4: `OpMode` exposes no Android `Context`

Found by inspecting the real SDK rather than assuming. `RobotCore`'s
`OpMode` extends `OpModeInternal`, and neither declares `getContext()` or
`getApplicationContext()`:

```
$ javap -cp classes.jar com.qualcomm.robotcore.eventloop.opmode.OpMode
public abstract class ...OpMode extends ...OpModeInternal {
  public volatile double time;
  public volatile ...Gamepad gamepad1;
  public volatile ...Gamepad gamepad2;
  public ...Telemetry telemetry;
  public volatile ...HardwareMap hardwareMap;
  ...
}
$ javap -cp classes.jar com.qualcomm.robotcore.eventloop.opmode.OpModeInternal
abstract class ...OpModeInternal {
  public static final int MS_BEFORE_FORCE_STOP_AFTER_STOP_REQUESTED;
  ... the same fields, plus internal bookkeeping ...
}
```

No Context accessor anywhere in the chain. So the obvious way to reach a
`Context` from an OpMode — `((Context) opMode).getExternalFilesDir(null)`, or
`opMode.getContext()` — does not exist. Engram's original implementation tried
`getContext()` reflectively, which would have found nothing on every real
device, making the app-external-files candidate dead code while its test
passed against a stand-in object that happened to expose the method.

The route that actually works is the one the SDK itself uses:

```java
org.firstinspires.ftc.robotcore.internal.system.AppUtil.getDefContext()
    // -> android.app.Application, a Context
```

Verified present on RobotCore 8.0 through 12.0. `OutputLocation` now tries three
routes in order: the object itself if it answers `getExternalFilesDir`,
`getContext`/`getApplicationContext` on the object, then `AppUtil`. All are
reflective, so this still costs no compile-time dependency.

One subtlety worth recording: `Method.invoke` enforces accessibility of the
*declaring class*, not just the method. Reaching the directory through
`AppUtil` works on a device because `android.app.Application` is public; had the
SDK returned something package-private, the call would have thrown
`IllegalAccessException` and been swallowed as "route unavailable". The test
double for `AppUtil` therefore returns a *public* nested class, and the failure
mode is a silent fallback rather than a crash.

## Version compatibility

`engram-recorder` compiles against `com.aaravlabs:synapse:0.5.1` and uses only
types present in it. `PublishListenerCapture` is reached entirely through
reflection, so the same Engram build works on either side of the hook:

| Synapse at runtime | Strategy | Coverage |
|--------------------|----------|----------|
| < 0.4.1 | decorator | OpMode hooks, nodes, gamepad. `bulkRead` needs `recording(...)`. |
| >= 0.4.1 (hook shipped) | listener | everything, automatically — including `bulkRead` |

`CaptureStrategies.isPublishListenerAvailable()` reports whether the hook type
is on the classpath at runtime, and `EngramSession#strategyName()` says which
strategy was chosen. `EngramSession#isSensorCaptureAutomatic()` keys off the
chosen strategy, so a forced decorator on a hook-capable Synapse still wraps
`bulkRead` readers via `recording(...)` instead of silently losing them.
