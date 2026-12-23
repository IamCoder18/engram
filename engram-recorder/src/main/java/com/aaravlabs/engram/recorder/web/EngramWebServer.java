package com.aaravlabs.engram.recorder.web;

import com.aaravlabs.engram.proto.EngramProto;
import com.aaravlabs.engram.recorder.RecorderLog;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * A tiny web UI served from the robot itself, for browsing the recordings in
 * one directory from any browser on the robot's network.
 *
 * <p>The design goal is "costs nothing unless someone is connected": after
 * {@link #start()} the only resource held is a listening {@link ServerSocket}
 * and one daemon thread blocked in {@code accept()} -- no polling, no parsed
 * recordings, no caches. Work happens per request: at most
 * {@value #MAX_WORKERS} connections at once, a recording is parsed on first
 * use (concurrent requests coalesce onto one parse) and kept in a small
 * cache bounded by total events, and live streaming (see {@code /api/live})
 * tails the file being written only while a client is attached.
 *
 * <p>Enabled by default through {@code EngramSession} and opt-out via
 * {@code RecorderConfig.withWebServerPort(0)} /
 * {@code @Recorded(webServerEnabled = false)}; see {@code RecorderConfig}.
 * The server is process-lifetime: closing an OpMode session unregisters the
 * live file but leaves the server listening, so finished runs stay browsable.
 * Stop it explicitly with {@link #stop()} or {@link #stopShared()}.
 *
 * <p>There is no authentication, matching the desktop {@code engram serve}:
 * anyone who can reach the port can read (not modify) the recordings.
 */
public final class EngramWebServer {

    /**
     * Default port: 36472 -- "ENGRA" on a phone keypad (E=3, N=6, G=4, R=7,
     * A=2; the full ENGRAM is 364726, past the port range, so the M drops).
     * Deliberately not 8080, which other robot tools commonly squat on.
     */
    public static final int DEFAULT_PORT = 36472;
    // Enough for a browser's parallel series fetches to queue instead of
    // being rejected; actual parsing is serialized separately (parseLock),
    // so extra workers mostly wait, holding only a thread each.
    static final int MAX_WORKERS = 32;
    private static final int MAX_CACHED_RECORDINGS = 4;
    // Total events held across the cache. A real match is ~300k events at
    // Biobuzz's publish rates, so this bounds cached heap to roughly one
    // big recording (plus small ones), not a season of them.
    private static final int MAX_CACHED_EVENTS = 400_000;
    private static final int LIVE_BATCH_MAX_EVENTS = 5000;
    private static final long LIVE_POLL_MS = 100L;
    // While a recording is being written its size/mtime change on every
    // flush; treating that as a cache miss reparsed the whole file per
    // request and saturated the RC. Serve a snapshot at most this old
    // instead (live points arrive over SSE, not refreshed series calls).
    // Non-final as a test seam.
    static long liveCacheTtlMs = 5000L;

    private static EngramWebServer shared;
    private static String sharedKey;

    private final File directory;
    private final int requestedPort;
    private final String bindAddress;
    private final RecorderLog log;
    private final AtomicInteger activeWorkers = new AtomicInteger();
    private final Set<Socket> openSockets = Collections.synchronizedSet(new HashSet<Socket>());
    private final Map<String, CacheEntry> cache =
            new LinkedHashMap<String, CacheEntry>(4, 0.75f, true);
    // Serializes cache-miss parses so N parallel requests for a changed
    // (e.g. live) file coalesce into one parse instead of N concurrent ones.
    private final Object parseLock = new Object();

    private ServerSocket serverSocket;
    private Thread acceptThread;
    private volatile boolean running;
    private volatile File liveFile;
    private byte[] indexHtml;

    private static final class CacheEntry {
        final RecordingParser.Parsed parsed;
        final long stamp;
        final long parsedAtMs;

        CacheEntry(RecordingParser.Parsed parsed, long stamp, long parsedAtMs) {
            this.parsed = parsed;
            this.stamp = stamp;
            this.parsedAtMs = parsedAtMs;
        }
    }

    private static final class Pt {
        final long t;
        final double v;

        Pt(long t, double v) {
            this.t = t;
            this.v = v;
        }
    }

    public EngramWebServer(File directory, int port) {
        this(directory, port, "0.0.0.0", RecorderLog.SILENT);
    }

    public EngramWebServer(File directory, int port, String bindAddress) {
        this(directory, port, bindAddress, RecorderLog.SILENT);
    }

    public EngramWebServer(File directory, int port, String bindAddress, RecorderLog log) {
        if (directory == null) {
            throw new IllegalArgumentException("directory must not be null");
        }
        if (port < 0 || port > 65535) {
            throw new IllegalArgumentException("port out of range: " + port);
        }
        this.directory = directory.getAbsoluteFile();
        this.requestedPort = port;
        this.bindAddress = bindAddress == null ? "0.0.0.0" : bindAddress;
        this.log = log == null ? RecorderLog.SILENT : log;
    }

    /**
     * The process-wide server for {@code directory}:{@code port}, started if
     * needed. Repeated calls with the same directory and port return the same
     * running instance; a different directory or port replaces it.
     */
    public static synchronized EngramWebServer ensureStarted(File directory, int port, RecorderLog log)
            throws IOException {
        String key = directory.getAbsolutePath() + ":" + port;
        if (shared != null && shared.isRunning() && key.equals(sharedKey)) {
            return shared;
        }
        if (shared != null) {
            shared.stop();
        }
        shared = new EngramWebServer(directory, port, "0.0.0.0", log);
        sharedKey = key;
        shared.start();
        return shared;
    }

    /** Stops the process-wide server started by {@link #ensureStarted}, if any. */
    public static synchronized void stopShared() {
        if (shared != null) {
            shared.stop();
            shared = null;
            sharedKey = null;
        }
    }

    /** Binds the listening socket and starts the accept thread. Idempotent. */
    public synchronized void start() throws IOException {
        if (running) {
            return;
        }
        ServerSocket socket = new ServerSocket();
        socket.setReuseAddress(true);
        socket.bind(new InetSocketAddress(bindAddress, requestedPort));
        this.serverSocket = socket;
        this.running = true;
        Thread thread = new Thread(new Runnable() {
            @Override
            public void run() {
                acceptLoop(socket);
            }
        }, "engram-web");
        thread.setDaemon(true);
        this.acceptThread = thread;
        thread.start();
    }

    /** Stops listening and closes any in-flight connections. Idempotent. */
    public synchronized void stop() {
        running = false;
        if (serverSocket != null) {
            try {
                serverSocket.close();
            } catch (IOException ignored) {
                // Closing anyway.
            }
            serverSocket = null;
        }
        synchronized (openSockets) {
            for (Socket s : new ArrayList<Socket>(openSockets)) {
                try {
                    s.close();
                } catch (IOException ignored) {
                    // Closing anyway.
                }
            }
            openSockets.clear();
        }
        synchronized (EngramWebServer.class) {
            if (shared == this) {
                shared = null;
                sharedKey = null;
            }
        }
    }

    public synchronized boolean isRunning() {
        return running && serverSocket != null && !serverSocket.isClosed();
    }

    /** The bound port, or the requested port if not started (0 means ephemeral). */
    public synchronized int port() {
        return serverSocket != null ? serverSocket.getLocalPort() : requestedPort;
    }

    public File directory() {
        return directory;
    }

    /** Marks {@code file} as the recording currently being written (shown as LIVE). */
    public void setLiveFile(File file) {
        this.liveFile = file == null ? null : file.getAbsoluteFile();
    }

    /** Clears the live marker if it refers to {@code file}. The server keeps running. */
    public void clearLiveFile(File file) {
        if (file != null && file.getAbsoluteFile().equals(liveFile)) {
            liveFile = null;
        }
    }

    public File liveFile() {
        return liveFile;
    }

    private boolean isLive(File file) {
        File live = liveFile;
        return live != null && live.equals(file.getAbsoluteFile());
    }

    // ---- accept / dispatch -------------------------------------------------

    private void acceptLoop(ServerSocket socket) {
        while (running) {
            final Socket client;
            try {
                client = socket.accept();
            } catch (IOException e) {
                if (running) {
                    log.warn("engram web server accept failed: " + e);
                }
                return;
            }
            if (activeWorkers.get() >= MAX_WORKERS) {
                try {
                    writeSimple(client.getOutputStream(), 503, "Service Unavailable",
                            "too many connections");
                } catch (IOException ignored) {
                    // Nothing useful to do.
                }
                closeQuietly(client);
                continue;
            }
            openSockets.add(client);
            activeWorkers.incrementAndGet();
            Thread worker = new Thread(new Runnable() {
                @Override
                public void run() {
                    try {
                        handle(client);
                    } catch (Throwable t) {
                        // On Android an uncaught exception on ANY thread
                        // kills the whole app process mid-match. A web
                        // request must never be able to do that.
                        log.warn("engram web server worker failed: " + t);
                    } finally {
                        activeWorkers.decrementAndGet();
                        openSockets.remove(client);
                        closeQuietly(client);
                    }
                }
            }, "engram-web-client");
            worker.setDaemon(true);
            try {
                worker.start();
            } catch (Throwable t) {
                activeWorkers.decrementAndGet();
                openSockets.remove(client);
                closeQuietly(client);
                log.warn("engram web server could not start worker: " + t);
            }
        }
    }

    private void handle(Socket client) {
        try {
            client.setSoTimeout(30_000);
            BufferedInputStream in = new BufferedInputStream(client.getInputStream(), 16 * 1024);
            BufferedOutputStream out = new BufferedOutputStream(client.getOutputStream(), 16 * 1024);
            String requestLine = readLine(in, 8192);
            if (requestLine == null) {
                return;
            }
            // Consume (and ignore) headers; this server only ever sees GETs.
            for (int i = 0; i < 64; i++) {
                String header = readLine(in, 8192);
                if (header == null || header.isEmpty()) {
                    break;
                }
            }
            String[] parts = requestLine.split(" ");
            if (parts.length < 2) {
                writeText(out, 400, "Bad Request", "bad request line");
                out.flush();
                return;
            }
            if (!"GET".equals(parts[0])) {
                writeText(out, 405, "Method Not Allowed", "only GET is supported");
                out.flush();
                return;
            }
            String target = parts[1];
            String path = target;
            String query = "";
            int q = target.indexOf('?');
            if (q >= 0) {
                path = target.substring(0, q);
                query = target.substring(q + 1);
            }
            Map<String, List<String>> params = parseQuery(query);
            try {
                route(path, params, client, out);
            } catch (IllegalArgumentException e) {
                writeText(out, 400, "Bad Request", e.getMessage());
            }
            out.flush();
        } catch (IOException e) {
            if (running) {
                log.warn("engram web server connection failed: " + e);
            }
        } catch (Throwable t) {
            // Last line of defense (see the worker wrapper): log and drop
            // the connection; never propagate into the RC app process.
            log.warn("engram web server request failed: " + t);
        }
    }

    private void route(String path, Map<String, List<String>> params, Socket client,
                       BufferedOutputStream out) throws IOException {
        if ("/".equals(path) || "/index.html".equals(path)) {
            byte[] html = indexHtml();
            writeBytes(out, 200, "OK", "text/html; charset=utf-8", html);
        } else if ("/api/recordings".equals(path)) {
            writeJson(out, recordingsJson());
        } else if ("/api/state".equals(path)) {
            writeJson(out, stateJson(params.get("rec")));
        } else if ("/api/series".equals(path)) {
            writeJson(out, seriesJson(params));
        } else if ("/api/export".equals(path)) {
            exportCsv(params, out);
        } else if ("/api/live".equals(path)) {
            client.setSoTimeout(0);
            streamLive(params, client, out);
        } else {
            writeText(out, 404, "Not Found", "not found: " + path);
        }
    }

    // ---- recordings --------------------------------------------------------

    private List<File> listRecordings() {
        File[] files = directory.listFiles();
        List<File> out = new ArrayList<>();
        if (files != null) {
            for (File f : files) {
                String name = f.getName();
                if ((name.endsWith(".engram") || name.endsWith(".engram.gz")) && f.isFile()) {
                    out.add(f);
                }
            }
        }
        Collections.sort(out, new Comparator<File>() {
            @Override
            public int compare(File a, File b) {
                int byTime = Long.compare(b.lastModified(), a.lastModified());
                return byTime != 0 ? byTime : a.getName().compareTo(b.getName());
            }
        });
        return out;
    }

    /** Resolves a client-supplied recording id to a file directly inside the directory. */
    private File resolve(String name) {
        if (name == null || name.isEmpty() || name.contains("/") || name.contains("\\")
                || name.contains("..")) {
            throw new IllegalArgumentException("unknown recording: " + name);
        }
        if (!name.endsWith(".engram") && !name.endsWith(".engram.gz")) {
            throw new IllegalArgumentException("unknown recording: " + name);
        }
        File file = new File(directory, name);
        try {
            if (!file.getCanonicalFile().getParentFile().equals(directory.getCanonicalFile())
                    || !file.isFile()) {
                throw new IllegalArgumentException("unknown recording: " + name);
            }
        } catch (IOException e) {
            throw new IllegalArgumentException("unknown recording: " + name);
        }
        return file;
    }

    private RecordingParser.Parsed parseCached(File file) throws IOException {
        long stamp = file.length() * 31L + file.lastModified();
        String key = file.getName();
        RecordingParser.Parsed hit = cacheHit(key, stamp, file);
        if (hit != null) {
            return hit;
        }
        // Single-flight: concurrent cache misses (a browser fetching dozens
        // of series at once) wait here and reuse the first one's parse.
        synchronized (parseLock) {
            hit = cacheHit(key, stamp, file);
            if (hit != null) {
                return hit;
            }
            RecordingParser.Parsed parsed = RecordingParser.parse(file);
            long parsedStamp = file.length() * 31L + file.lastModified();
            synchronized (cache) {
                cache.put(key, new CacheEntry(parsed, parsedStamp, System.currentTimeMillis()));
                evictCacheLocked();
            }
            return parsed;
        }
    }

    private RecordingParser.Parsed cacheHit(String key, long stamp, File file) {
        synchronized (cache) {
            CacheEntry entry = cache.get(key);
            if (entry == null) {
                return null;
            }
            if (entry.stamp == stamp) {
                return entry.parsed;
            }
            // A growing live file changes its stamp constantly; serve the
            // recent snapshot rather than reparsing on every request.
            if (isLive(file) && System.currentTimeMillis() - entry.parsedAtMs < liveCacheTtlMs) {
                return entry.parsed;
            }
            return null;
        }
    }

    private void evictCacheLocked() {
        while (cache.size() > 1
                && (cache.size() > MAX_CACHED_RECORDINGS || cachedEventCountLocked() > MAX_CACHED_EVENTS)) {
            String eldest = cache.keySet().iterator().next();
            cache.remove(eldest);
        }
    }

    private int cachedEventCountLocked() {
        int total = 0;
        for (CacheEntry entry : cache.values()) {
            total += entry.parsed.eventCount;
        }
        return total;
    }

    private String recordingsJson() {
        StringBuilder sb = new StringBuilder("{\"recordings\":[");
        boolean first = true;
        for (File f : listRecordings()) {
            if (!first) {
                sb.append(',');
            }
            first = false;
            RecordingParser.Header header = RecordingParser.readHeader(f);
            sb.append('{');
            appendStr(sb, "id", f.getName());
            sb.append(',');
            appendStr(sb, "label", f.getName());
            sb.append(',');
            appendStr(sb, "opMode", header != null && !header.opMode.isEmpty()
                    ? header.opMode : f.getName());
            sb.append(',');
            sb.append("\"startEpochMs\":").append(header != null ? header.startEpochMs : 0L);
            sb.append(",\"sizeBytes\":").append(f.length());
            sb.append(",\"modifiedMs\":").append(f.lastModified());
            sb.append(",\"live\":").append(isLive(f));
            sb.append('}');
        }
        sb.append("]}");
        return sb.toString();
    }

    private String stateJson(List<String> recNames) {
        List<File> files = new ArrayList<>();
        if (recNames == null || recNames.isEmpty()) {
            files.addAll(listRecordings());
        } else {
            for (String name : recNames) {
                files.add(resolve(name));
            }
        }
        StringBuilder sb = new StringBuilder("{\"recordings\":[");
        boolean firstRec = true;
        for (File file : files) {
            RecordingParser.Parsed parsed;
            try {
                parsed = parseCached(file);
            } catch (IOException e) {
                throw new IllegalArgumentException("cannot read recording " + file.getName()
                        + ": " + e.getMessage());
            }
            if (!firstRec) {
                sb.append(',');
            }
            firstRec = false;
            appendRecordJson(sb, file, parsed);
        }
        sb.append("]}");
        return sb.toString();
    }

    private void appendRecordJson(StringBuilder sb, File file, RecordingParser.Parsed p) {
        sb.append('{');
        appendStr(sb, "id", file.getName());
        sb.append(',');
        appendStr(sb, "label", file.getName());
        sb.append(',');
        appendStr(sb, "opMode", p.opMode);
        sb.append(",\"formatVersion\":").append(p.formatVersion);
        sb.append(",\"startEpochMs\":").append(p.startEpochMs);
        sb.append(",\"durationUs\":").append(p.durationUs());
        sb.append(",\"events\":").append(p.eventCount);
        sb.append(",\"initUs\":").append(p.initUs);
        sb.append(",\"startUs\":").append(p.startUs);
        sb.append(",\"stopUs\":").append(p.stopUs);
        sb.append(",\"truncated\":").append(p.truncated);
        if (p.truncated && !p.truncationReason.isEmpty()) {
            sb.append(',');
            appendStr(sb, "truncation", p.truncationReason);
        }
        sb.append(",\"live\":").append(isLive(file));

        int declared = 0;
        int observed = 0;
        List<String> unobserved = new ArrayList<>();
        for (RecordingParser.Topic t : p.topics) {
            if (t.declared) {
                declared++;
                if (t.publishCount() == 0) {
                    unobserved.add(t.name);
                }
            }
            if (t.publishCount() > 0) {
                observed++;
            }
        }
        boolean finalized = p.stopUs >= 0;
        List<String[]> findings = new ArrayList<>();
        if (!finalized) {
            findings.add(new String[]{"unfinalized",
                    "no LIFECYCLE_STOP: the run was killed, crashed, or lost power before it closed"});
        }
        if (p.truncated) {
            findings.add(new String[]{"truncated",
                    p.truncationReason.isEmpty() ? "file ends mid-message" : p.truncationReason});
        }
        if (!unobserved.isEmpty()) {
            findings.add(new String[]{"declared-not-observed",
                    "declared but never published to"});
        }
        boolean complete = findings.isEmpty() && finalized;

        sb.append(",\"capture\":{");
        sb.append("\"complete\":").append(complete);
        sb.append(",\"finalized\":").append(finalized);
        sb.append(",\"declared\":").append(declared);
        sb.append(",\"observed\":").append(observed);
        sb.append(",\"findings\":[");
        boolean firstFinding = true;
        for (String[] f : findings) {
            if (!firstFinding) {
                sb.append(',');
            }
            firstFinding = false;
            sb.append('{');
            appendStr(sb, "code", f[0]);
            sb.append(',');
            appendStr(sb, "message", f[1]);
            sb.append(",\"topics\":[");
            if ("declared-not-observed".equals(f[0])) {
                for (int i = 0; i < unobserved.size(); i++) {
                    if (i > 0) {
                        sb.append(',');
                    }
                    sb.append(q(unobserved.get(i)));
                }
            }
            sb.append("]}");
        }
        sb.append("]}");

        sb.append(",\"topics\":[");
        boolean firstTopic = true;
        for (RecordingParser.Topic t : p.topics) {
            if (!firstTopic) {
                sb.append(',');
            }
            firstTopic = false;
            appendTopicJson(sb, t);
        }
        sb.append("]}");
    }

    private void appendTopicJson(StringBuilder sb, RecordingParser.Topic t) {
        int numeric = 0;
        int bools = 0;
        double mn = 0;
        double mx = 0;
        double sum = 0;
        Set<String> texts = new LinkedHashSet<>();
        for (RecordingParser.Sample s : t.samples) {
            if (s.kind == RecordingParser.NUMERIC) {
                if (numeric == 0) {
                    mn = mx = s.numeric;
                } else {
                    mn = Math.min(mn, s.numeric);
                    mx = Math.max(mx, s.numeric);
                }
                sum += s.numeric;
                numeric++;
            } else if (s.kind == RecordingParser.BOOL) {
                bools++;
            } else if (s.kind == RecordingParser.TEXT) {
                if (texts.size() < 8) {
                    texts.add(s.text);
                }
            }
        }
        String kind;
        int numericCount = numeric;
        if (numeric > 0) {
            kind = "numeric";
        } else if (bools > 0) {
            kind = "bool";
            numericCount = bools;
            mn = 0;
            mx = 0;
            sum = 0;
            mn = 0;
            mx = 0;
            for (RecordingParser.Sample s : t.samples) {
                if (s.kind == RecordingParser.BOOL) {
                    double d = s.bool ? 1.0 : 0.0;
                    sum += d;
                    mx = Math.max(mx, d);
                }
            }
        } else if (!texts.isEmpty()) {
            kind = "text";
        } else {
            kind = "unrecorded";
        }
        long spanUs = t.publishCount() > 1 ? t.lastTimeUs() - t.firstTimeUs() : 0;
        double rateHz = spanUs > 0 ? t.publishCount() * 1_000_000.0 / spanUs : 0.0;

        sb.append('{');
        sb.append("\"id\":").append(t.id);
        sb.append(',');
        appendStr(sb, "name", t.name);
        sb.append(',');
        appendStr(sb, "javaType", t.javaType);
        sb.append(',');
        appendStr(sb, "valueType", t.declaredType.name());
        sb.append(',');
        appendStr(sb, "kind", kind);
        sb.append(",\"publishes\":").append(t.publishCount());
        sb.append(",\"unrecorded\":").append(t.unrecordedCount());
        sb.append(",\"numericCount\":").append(numericCount);
        sb.append(",\"firstUs\":").append(t.publishCount() > 0 ? Long.toString(t.firstTimeUs()) : "null");
        sb.append(",\"lastUs\":").append(t.publishCount() > 0 ? Long.toString(t.lastTimeUs()) : "null");
        sb.append(",\"min\":").append(numericCount > 0 ? num(mn) : "null");
        sb.append(",\"max\":").append(numericCount > 0 ? num(mx) : "null");
        sb.append(",\"mean\":").append(numericCount > 0 ? num(sum / numericCount) : "null");
        sb.append(",\"rateHz\":").append(num(rateHz));
        if ("text".equals(kind)) {
            sb.append(",\"sampleValues\":[");
            boolean first = true;
            for (String text : texts) {
                if (!first) {
                    sb.append(',');
                }
                first = false;
                sb.append(q(text));
            }
            sb.append(']');
        }
        sb.append('}');
    }

    // ---- series --------------------------------------------------------------

    private String seriesJson(Map<String, List<String>> params) throws IOException {
        String recName = param(params, "rec");
        File file = resolve(recName);
        RecordingParser.Parsed parsed = parseCached(file);
        String topicName = param(params, "topic");
        RecordingParser.Topic topic = topicName == null ? null : parsed.topic(topicName);
        if (topic == null) {
            throw new IllegalArgumentException("unknown topic: " + topicName);
        }
        long fromUs = parseLongParam(params, "from", 0L);
        long toUs = parseLongParam(params, "to", Long.MAX_VALUE);
        int maxPts = (int) parseLongParam(params, "max", 2000L);
        if (maxPts <= 0) {
            maxPts = 2000;
        }
        String method = param(params, "method");
        if (method == null || method.isEmpty()) {
            method = "minmax";
        }
        long shift = alignShift(parsed, param(params, "align"));

        List<Pt> points = new ArrayList<>();
        List<Long> ticks = new ArrayList<>();
        Set<String> texts = new LinkedHashSet<>();
        double mn = 0;
        double mx = 0;
        double sum = 0;
        int numeric = 0;
        int windowCount = 0;
        for (RecordingParser.Sample s : topic.samples) {
            long t = s.timeUs - shift;
            if (t < fromUs || t > toUs) {
                continue;
            }
            windowCount++;
            if (s.kind == RecordingParser.NUMERIC || s.kind == RecordingParser.BOOL) {
                double v = s.kind == RecordingParser.BOOL ? (s.bool ? 1.0 : 0.0) : s.numeric;
                points.add(new Pt(t, v));
                if (numeric == 0 || v < mn) {
                    mn = v;
                }
                if (numeric == 0 || v > mx) {
                    mx = v;
                }
                sum += v;
                numeric++;
            } else {
                if (ticks.size() < 5000) {
                    ticks.add(t);
                }
                if (s.kind == RecordingParser.TEXT && texts.size() < 32) {
                    texts.add(s.text);
                }
            }
        }
        int total = points.size();
        List<Pt> sampled = downsample(points, method, maxPts);

        StringBuilder sb = new StringBuilder();
        sb.append('{');
        appendStr(sb, "rec", file.getName());
        sb.append(',');
        appendStr(sb, "topic", topicName);
        sb.append(",\"shiftUs\":").append(shift);
        sb.append(",\"fromUs\":").append(fromUs);
        sb.append(",\"toUs\":").append(toUs == Long.MAX_VALUE ? Long.MAX_VALUE : toUs);
        sb.append(",\"totalInWindow\":").append(windowCount);
        sb.append(",\"numericInWindow\":").append(numeric);
        sb.append(",\"points\":[");
        for (int i = 0; i < sampled.size(); i++) {
            if (i > 0) {
                sb.append(',');
            }
            Pt p = sampled.get(i);
            sb.append("{\"t\":").append(p.t).append(",\"v\":").append(num(p.v)).append('}');
        }
        sb.append("],\"ticks\":[");
        for (int i = 0; i < ticks.size(); i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append(ticks.get(i));
        }
        sb.append("],\"texts\":[");
        boolean firstText = true;
        for (String text : texts) {
            if (!firstText) {
                sb.append(',');
            }
            firstText = false;
            sb.append(q(text));
        }
        sb.append("],\"min\":").append(numeric > 0 ? num(mn) : "null");
        sb.append(",\"max\":").append(numeric > 0 ? num(mx) : "null");
        sb.append(",\"mean\":").append(numeric > 0 ? num(sum / numeric) : "null");
        sb.append(",\"downsampledFrom\":").append(total);
        sb.append('}');
        return sb.toString();
    }

    private void exportCsv(Map<String, List<String>> params, BufferedOutputStream out) throws IOException {
        String recName = param(params, "rec");
        File file = resolve(recName);
        String topicName = param(params, "topic");
        if (topicName == null || topicName.isEmpty()) {
            throw new IllegalArgumentException("topic is required for export");
        }
        String format = param(params, "format");
        if (format != null && !"csv".equalsIgnoreCase(format)) {
            throw new IllegalArgumentException("unsupported export format: " + format);
        }
        RecordingParser.Parsed parsed = parseCached(file);
        RecordingParser.Topic topic = parsed.topic(topicName);
        if (topic == null) {
            throw new IllegalArgumentException("unknown topic: " + topicName);
        }
        long shift = alignShift(parsed, param(params, "align"));
        long fromUs = parseLongParam(params, "from", 0L);
        long toUs = parseLongParam(params, "to", Long.MAX_VALUE);

        StringBuilder csv = new StringBuilder("time_us,value\n");
        for (RecordingParser.Sample s : topic.samples) {
            long t = s.timeUs - shift;
            if (t < fromUs || t > toUs) {
                continue;
            }
            csv.append(t).append(',');
            if (s.kind == RecordingParser.NUMERIC) {
                csv.append(num(s.numeric));
            } else if (s.kind == RecordingParser.BOOL) {
                csv.append(s.bool ? "1" : "0");
            } else if (s.kind == RecordingParser.TEXT) {
                csv.append(csvField(s.text));
            }
            csv.append('\n');
        }
        byte[] body = csv.toString().getBytes(StandardCharsets.UTF_8);
        String filename = topicName.replace('/', '_') + ".csv";
        // The disposition is a header line, so it belongs before the blank
        // line that ends the header block (and outside Content-Length).
        writeRaw(out, ("HTTP/1.1 200 OK\r\n"
                + "Content-Type: text/csv; charset=utf-8\r\n"
                + "Content-Length: " + body.length + "\r\n"
                + "Content-Disposition: attachment; filename=\"" + filename + "\"\r\n"
                + "Connection: close\r\n\r\n").getBytes(StandardCharsets.UTF_8));
        out.write(body);
    }

    // ---- live streaming (SSE) ------------------------------------------------

    private void streamLive(Map<String, List<String>> params, Socket client,
                            BufferedOutputStream out) throws IOException {
        String recName = param(params, "rec");
        File file = resolve(recName);
        if (recName.endsWith(".gz")) {
            throw new IllegalArgumentException("live streaming requires an uncompressed recording");
        }
        writeRaw(out, ("HTTP/1.1 200 OK\r\n"
                + "Content-Type: text/event-stream\r\n"
                + "Cache-Control: no-cache\r\n"
                + "Connection: keep-alive\r\n\r\n").getBytes(StandardCharsets.UTF_8));
        out.flush();

        // Clients that already plotted a snapshot pass afterUs (rel_time_us
        // of the newest plotted sample): history before it is scanned for
        // topic declarations but not re-serialized/replayed, which at real
        // publish rates is hundreds of thousands of events of JSON churn.
        long afterUs = parseLongParam(params, "afterUs", -1L);
        RecordingParser.TailReader tail = new RecordingParser.TailReader(file);
        try {
            long lastPing = System.currentTimeMillis();
            while (running && !client.isClosed()) {
                StringBuilder batch = null;
                int drained = 0;
                boolean stopSeen = false;
                EngramProto.RecordingEvent e;
                while (drained < LIVE_BATCH_MAX_EVENTS && (e = tail.next()) != null) {
                    drained++;
                    if (e.getRelTimeUs() <= afterUs) {
                        continue;
                    }
                    if (batch == null) {
                        batch = new StringBuilder("{\"rec\":").append(q(file.getName()))
                                .append(",\"events\":[");
                    } else {
                        batch.append(',');
                    }
                    appendLiveEvent(batch, tail, e);
                    if (e.getEventCase() == EngramProto.RecordingEvent.EventCase.LIFECYCLE
                            && e.getLifecycle().getType()
                            == EngramProto.LifecycleEvent.Type.LIFECYCLE_STOP) {
                        stopSeen = true;
                    }
                }
                if (batch != null) {
                    batch.append("]}");
                    writeRaw(out, ("data: " + batch + "\n\n").getBytes(StandardCharsets.UTF_8));
                    out.flush();
                    lastPing = System.currentTimeMillis();
                    if (stopSeen) {
                        return;
                    }
                } else {
                    long now = System.currentTimeMillis();
                    if (now - lastPing >= 5000L) {
                        writeRaw(out, ": ping\n\n".getBytes(StandardCharsets.UTF_8));
                        out.flush();
                        lastPing = now;
                    }
                    Thread.sleep(LIVE_POLL_MS);
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Throwable t) {
            // Same containment as the worker wrapper: a streaming failure
            // drops this connection, never the robot app.
            if (running) {
                log.warn("engram web server live stream failed: " + t);
            }
        } finally {
            tail.close();
        }
    }

    private void appendLiveEvent(StringBuilder sb, RecordingParser.TailReader tail,
                                 EngramProto.RecordingEvent e) {
        sb.append('{');
        sb.append("\"t\":").append(e.getRelTimeUs());
        switch (e.getEventCase()) {
            case TOPIC_DECLARATION:
                sb.append(",\"type\":\"declare\"");
                sb.append(',');
                appendStr(sb, "topic", e.getTopicDeclaration().getName());
                break;
            case PUBLISH: {
                int id = e.getPublish().getTopicId();
                sb.append(",\"type\":\"publish\"");
                sb.append(',');
                appendStr(sb, "topic", tail.topicName(id));
                EngramProto.TopicValue v = e.getPublish().getValue();
                switch (v.getValCase()) {
                    case DOUBLE_VAL:
                        sb.append(",\"v\":").append(num(v.getDoubleVal()));
                        break;
                    case FLOAT_VAL:
                        sb.append(",\"v\":").append(num(v.getFloatVal()));
                        break;
                    case INT32_VAL:
                        sb.append(",\"v\":").append(v.getInt32Val());
                        break;
                    case INT64_VAL:
                        sb.append(",\"v\":").append(v.getInt64Val());
                        break;
                    case BOOL_VAL:
                        sb.append(",\"v\":").append(v.getBoolVal() ? 1 : 0);
                        break;
                    case STRING_VAL:
                        sb.append(',');
                        appendStr(sb, "text", v.getStringVal());
                        break;
                    case BYTES_VAL:
                        sb.append(',');
                        appendStr(sb, "text",
                                new String(v.getBytesVal().toByteArray(), StandardCharsets.UTF_8));
                        break;
                    default:
                        sb.append(",\"v\":null");
                        break;
                }
                break;
            }
            case LIFECYCLE:
                sb.append(",\"type\":\"lifecycle\"");
                sb.append(',');
                String event;
                switch (e.getLifecycle().getType()) {
                    case LIFECYCLE_INIT:
                        event = "init";
                        break;
                    case LIFECYCLE_START:
                        event = "start";
                        break;
                    case LIFECYCLE_STOP:
                        event = "stop";
                        break;
                    default:
                        event = "unknown";
                        break;
                }
                appendStr(sb, "event", event);
                break;
            default:
                sb.append(",\"type\":\"unknown\"");
                break;
        }
        sb.append('}');
    }

    // ---- downsampling (ported from the desktop Go webui) ---------------------

    static List<Pt> downsample(List<Pt> points, String method, int max) {
        if (max <= 0 || points.size() <= max) {
            return points;
        }
        if ("lttb".equals(method)) {
            return lttb(points, max);
        }
        if ("mean".equals(method)) {
            List<Pt> out = new ArrayList<>(max);
            for (int c = 0; c < max; c++) {
                int lo = c * points.size() / max;
                int hi = (c + 1) * points.size() / max;
                if (hi <= lo) {
                    hi = lo + 1;
                }
                double sum = 0;
                for (int i = lo; i < hi; i++) {
                    sum += points.get(i).v;
                }
                out.add(new Pt(points.get(lo).t, sum / (hi - lo)));
            }
            return out;
        }
        int buckets = max / 2;
        if (buckets < 1) {
            buckets = 1;
        }
        List<Pt> out = new ArrayList<>(max);
        for (int c = 0; c < buckets; c++) {
            int lo = c * points.size() / buckets;
            int hi = (c + 1) * points.size() / buckets;
            int mnI = lo;
            int mxI = lo;
            for (int i = lo + 1; i < hi; i++) {
                if (points.get(i).v < points.get(mnI).v) {
                    mnI = i;
                }
                if (points.get(i).v > points.get(mxI).v) {
                    mxI = i;
                }
            }
            if (mnI == mxI) {
                out.add(points.get(mnI));
            } else if (mnI < mxI) {
                out.add(points.get(mnI));
                out.add(points.get(mxI));
            } else {
                out.add(points.get(mxI));
                out.add(points.get(mnI));
            }
        }
        Collections.sort(out, new Comparator<Pt>() {
            @Override
            public int compare(Pt a, Pt b) {
                return Long.compare(a.t, b.t);
            }
        });
        return out;
    }

    private static List<Pt> lttb(List<Pt> data, int threshold) {
        List<Pt> out = new ArrayList<>(threshold);
        out.add(data.get(0));
        double every = (double) (data.size() - 2) / (threshold - 2);
        int a = 0;
        for (int i = 0; i < threshold - 2; i++) {
            int avgStart = (int) ((i + 1) * every);
            int avgEnd = (int) ((i + 2) * every);
            if (avgEnd > data.size()) {
                avgEnd = data.size();
            }
            double avgT = 0;
            double avgV = 0;
            int n = 0;
            for (int k = avgStart; k < avgEnd; k++) {
                avgT += data.get(k).t;
                avgV += data.get(k).v;
                n++;
            }
            if (n > 0) {
                avgT /= n;
                avgV /= n;
            }
            int rangeStart = (int) (i * every) + 1;
            int rangeEnd = (int) ((i + 1) * every) + 1;
            if (rangeEnd > data.size()) {
                rangeEnd = data.size();
            }
            int best = rangeStart;
            double bestArea = -1.0;
            for (int k = rangeStart; k < rangeEnd; k++) {
                double area = Math.abs((data.get(a).t - avgT) * (data.get(k).t - data.get(a).t)
                        - (data.get(a).t - data.get(k).t) * (avgV - data.get(a).v));
                if (area > bestArea) {
                    bestArea = area;
                    best = k;
                }
            }
            if (best < data.size()) {
                out.add(data.get(best));
                a = best;
            }
        }
        out.add(data.get(data.size() - 1));
        return out;
    }

    // ---- helpers ---------------------------------------------------------------

    private static long alignShift(RecordingParser.Parsed p, String align) {
        if ("init".equals(align)) {
            return p.initUs >= 0 ? p.initUs : 0;
        }
        if ("start".equals(align)) {
            if (p.startUs >= 0) {
                return p.startUs;
            }
            return p.initUs >= 0 ? p.initUs : 0;
        }
        return 0;
    }

    private byte[] indexHtml() throws IOException {
        if (indexHtml != null) {
            return indexHtml;
        }
        InputStream in = getClass().getResourceAsStream("/com/aaravlabs/engram/recorder/web/index.html");
        if (in == null) {
            indexHtml = ("<html><body><h1>Engram</h1><p>UI assets missing.</p></body></html>")
                    .getBytes(StandardCharsets.UTF_8);
            return indexHtml;
        }
        try (InputStream stream = in) {
            indexHtml = RecordingParser.readAll(stream);
        }
        return indexHtml;
    }

    private static Map<String, List<String>> parseQuery(String query) {
        Map<String, List<String>> out = new LinkedHashMap<>();
        if (query == null || query.isEmpty()) {
            return out;
        }
        for (String pair : query.split("&")) {
            int eq = pair.indexOf('=');
            String name = eq >= 0 ? pair.substring(0, eq) : pair;
            String value = eq >= 0 ? pair.substring(eq + 1) : "";
            try {
                name = URLDecoder.decode(name, "UTF-8");
                value = URLDecoder.decode(value, "UTF-8");
            } catch (Exception ignored) {
                // Keep raw values; resolve() will reject anything odd.
            }
            List<String> values = out.get(name);
            if (values == null) {
                values = new ArrayList<>();
                out.put(name, values);
            }
            values.add(value);
        }
        return out;
    }

    private static String param(Map<String, List<String>> params, String name) {
        List<String> values = params.get(name);
        return values == null || values.isEmpty() ? null : values.get(0);
    }

    private static long parseLongParam(Map<String, List<String>> params, String name, long fallback) {
        String value = param(params, name);
        if (value == null) {
            return fallback;
        }
        try {
            return Long.parseLong(value);
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private static String readLine(BufferedInputStream in, int maxLen) throws IOException {
        StringBuilder sb = new StringBuilder();
        int b;
        boolean any = false;
        while ((b = in.read()) >= 0) {
            any = true;
            if (b == '\n') {
                break;
            }
            if (b != '\r') {
                sb.append((char) b);
                if (sb.length() > maxLen) {
                    throw new IllegalArgumentException("request line or header too long");
                }
            }
        }
        if (!any && sb.length() == 0) {
            return null;
        }
        return sb.toString();
    }

    private static void writeHeader(OutputStream out, int code, String reason,
                                    String contentType, long contentLength) throws IOException {
        writeRaw(out, ("HTTP/1.1 " + code + " " + reason + "\r\n"
                + "Content-Type: " + contentType + "\r\n"
                + "Content-Length: " + contentLength + "\r\n"
                + "Connection: close\r\n\r\n").getBytes(StandardCharsets.UTF_8));
    }

    private static void writeBytes(OutputStream out, int code, String reason,
                                   String contentType, byte[] body) throws IOException {
        writeHeader(out, code, reason, contentType, body.length);
        out.write(body);
    }

    private void writeJson(OutputStream out, String json) throws IOException {
        writeBytes(out, 200, "OK", "application/json", json.getBytes(StandardCharsets.UTF_8));
    }

    private static void writeText(OutputStream out, int code, String reason, String body)
            throws IOException {
        writeBytes(out, code, reason, "text/plain; charset=utf-8",
                (body == null ? "" : body).getBytes(StandardCharsets.UTF_8));
    }

    private static void writeSimple(OutputStream out, int code, String reason, String body)
            throws IOException {
        writeText(out, code, reason, body);
        out.flush();
    }

    private static void writeRaw(OutputStream out, byte[] bytes) throws IOException {
        out.write(bytes);
    }

    private static void closeQuietly(Socket socket) {
        try {
            socket.close();
        } catch (IOException ignored) {
            // Closing anyway.
        }
    }

    private static String csvField(String value) {
        if (value == null) {
            return "";
        }
        if (value.contains(",") || value.contains("\"") || value.contains("\n") || value.contains("\r")) {
            return '"' + value.replace("\"", "\"\"") + '"';
        }
        return value;
    }

    static String q(String value) {
        if (value == null) {
            return "\"\"";
        }
        StringBuilder sb = new StringBuilder(value.length() + 2);
        sb.append('"');
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '"':
                    sb.append("\\\"");
                    break;
                case '\\':
                    sb.append("\\\\");
                    break;
                case '\n':
                    sb.append("\\n");
                    break;
                case '\r':
                    sb.append("\\r");
                    break;
                case '\t':
                    sb.append("\\t");
                    break;
                default:
                    if (c < 0x20) {
                        sb.append(String.format("\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
                    break;
            }
        }
        sb.append('"');
        return sb.toString();
    }

    private static void appendStr(StringBuilder sb, String field, String value) {
        sb.append(q(field)).append(':').append(q(value));
    }

    static String num(double value) {
        if (Double.isNaN(value) || Double.isInfinite(value)) {
            return "null";
        }
        return Double.toString(value);
    }
}
