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
    // Total per-event entries (offsets/columnar samples) held across the
    // cache. A long practice file is ~2M events; at 8 bytes per offset
    // this bounds indexed heap to roughly one big recording.
    private static final int MAX_CACHED_OFFSETS = 3_000_000;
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
    private final Map<String, RecordingIndex> cache =
            new LinkedHashMap<String, RecordingIndex>(4, 0.75f, true);
    // Serializes index builds/refreshes so N parallel requests coalesce
    // onto one streaming pass instead of parsing concurrently.
    private final Object parseLock = new Object();

    private ServerSocket serverSocket;
    private Thread acceptThread;
    private volatile boolean running;
    private volatile File liveFile;
    private byte[] indexHtml;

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
            // Yield to robot/control threads: dashboard work is best-effort.
            worker.setPriority(Math.max(Thread.MIN_PRIORITY, Thread.NORM_PRIORITY - 2));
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

    /**
     * The index for {@code file}, brought up to date: built on first use,
     * incrementally appended thereafter (a live file never reparses history).
     * Concurrent callers coalesce onto one build via {@code parseLock}; while
     * the file is live, refreshes are additionally throttled by
     * {@link #liveCacheTtlMs} so a growing file is not rescanned per request.
     */
    private RecordingIndex indexFor(File file) throws IOException {
        String key = file.getName();
        RecordingIndex index;
        synchronized (cache) {
            index = cache.get(key);
            if (index == null) {
                index = new RecordingIndex(file);
                cache.put(key, index);
            }
        }
        synchronized (parseLock) {
            if (!index.isFresh(isLive(file), liveCacheTtlMs)) {
                index.refresh();
            }
            synchronized (cache) {
                // Re-put to refresh LRU order, then enforce budgets.
                cache.remove(key);
                cache.put(key, index);
                evictCacheLocked();
            }
        }
        return index;
    }

    private void evictCacheLocked() {
        while (cache.size() > 1
                && (cache.size() > MAX_CACHED_RECORDINGS || cachedOffsetCountLocked() > MAX_CACHED_OFFSETS)) {
            String eldest = cache.keySet().iterator().next();
            cache.remove(eldest);
        }
    }

    private long cachedOffsetCountLocked() {
        long total = 0;
        for (RecordingIndex index : cache.values()) {
            total += index.offsetCount();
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
            RecordingIndex index;
            try {
                index = indexFor(file);
            } catch (IOException e) {
                throw new IllegalArgumentException("cannot read recording " + file.getName()
                        + ": " + e.getMessage());
            }
            if (!firstRec) {
                sb.append(',');
            }
            firstRec = false;
            appendRecordJson(sb, file, index.snapshot());
        }
        sb.append("]}");
        return sb.toString();
    }

    private void appendRecordJson(StringBuilder sb, File file, RecordingIndex.Snapshot p) {
        sb.append('{');
        appendStr(sb, "id", file.getName());
        sb.append(',');
        appendStr(sb, "label", file.getName());
        sb.append(',');
        appendStr(sb, "opMode", p.opMode);
        sb.append(",\"formatVersion\":").append(p.formatVersion);
        sb.append(",\"startEpochMs\":").append(p.startEpochMs);
        long durationEnd = p.stopUs >= 0 ? p.stopUs : p.lastEventUs;
        long durationBegin = p.startUs >= 0 ? p.startUs : p.initUs;
        long durationUs = (durationEnd < 0 || durationBegin < 0) ? -1 : durationEnd - durationBegin;
        sb.append(",\"durationUs\":").append(durationUs);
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
        for (RecordingIndex.TopicSnapshot t : p.topics) {
            if (t.declared) {
                declared++;
                if (t.count == 0) {
                    unobserved.add(t.name);
                }
            }
            if (t.count > 0) {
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
        for (RecordingIndex.TopicSnapshot t : p.topics) {
            if (!firstTopic) {
                sb.append(',');
            }
            firstTopic = false;
            appendTopicJson(sb, t);
        }
        sb.append("]}");
    }

    private void appendTopicJson(StringBuilder sb, RecordingIndex.TopicSnapshot t) {
        String kind;
        int numericCount;
        double mn;
        double mx;
        double sum;
        if (t.numericCount > 0) {
            kind = "numeric";
            numericCount = t.numericCount;
            mn = t.numMin;
            mx = t.numMax;
            sum = t.numSum;
        } else if (t.boolCount > 0) {
            kind = "bool";
            numericCount = t.boolCount;
            mn = 0;
            mx = t.numSum > 0 ? 1.0 : 0.0;
            sum = t.numSum;
        } else if (!t.sampleTexts.isEmpty()) {
            kind = "text";
            numericCount = 0;
            mn = mx = sum = 0;
        } else {
            kind = "unrecorded";
            numericCount = 0;
            mn = mx = sum = 0;
        }
        long spanUs = t.count > 1 ? t.lastUs - t.firstUs : 0;
        double rateHz = spanUs > 0 ? t.count * 1_000_000.0 / spanUs : 0.0;

        sb.append('{');
        sb.append("\"id\":").append(t.id);
        sb.append(',');
        appendStr(sb, "name", t.name);
        sb.append(',');
        appendStr(sb, "javaType", t.javaType);
        sb.append(',');
        appendStr(sb, "valueType", valueTypeName(t.declaredType));
        sb.append(',');
        appendStr(sb, "kind", kind);
        sb.append(",\"publishes\":").append(t.count);
        sb.append(",\"unrecorded\":").append(t.unrecorded);
        sb.append(",\"numericCount\":").append(numericCount);
        sb.append(",\"firstUs\":").append(t.count > 0 ? Long.toString(t.firstUs) : "null");
        sb.append(",\"lastUs\":").append(t.count > 0 ? Long.toString(t.lastUs) : "null");
        sb.append(",\"min\":").append(numericCount > 0 ? num(mn) : "null");
        sb.append(",\"max\":").append(numericCount > 0 ? num(mx) : "null");
        sb.append(",\"mean\":").append(numericCount > 0 ? num(sum / numericCount) : "null");
        sb.append(",\"rateHz\":").append(num(rateHz));
        if ("text".equals(kind)) {
            sb.append(",\"sampleValues\":[");
            boolean first = true;
            for (String text : t.sampleTexts) {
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

    private static String valueTypeName(int valueType) {
        switch (valueType) {
            case 0: return "VALUE_TYPE_UNSPECIFIED";
            case 1: return "VALUE_TYPE_DOUBLE";
            case 2: return "VALUE_TYPE_FLOAT";
            case 3: return "VALUE_TYPE_INT32";
            case 4: return "VALUE_TYPE_INT64";
            case 5: return "VALUE_TYPE_BOOL";
            case 6: return "VALUE_TYPE_STRING";
            case 7: return "VALUE_TYPE_BYTES";
            default: return "UNRECOGNIZED";
        }
    }

    // ---- series --------------------------------------------------------------

    private String seriesJson(Map<String, List<String>> params) throws IOException {
        String recName = param(params, "rec");
        File file = resolve(recName);
        RecordingIndex index = indexFor(file);
        String topicName = param(params, "topic");
        RecordingIndex.TopicState topic = topicName == null ? null : index.topicByName(topicName);
        if (topic == null) {
            throw new IllegalArgumentException("unknown topic: " + topicName);
        }
        RecordingIndex.Snapshot snapshot = index.snapshot();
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
        long shift = alignShift(snapshot, param(params, "align"));
        if (toUs == Long.MAX_VALUE) {
            for (RecordingIndex.TopicSnapshot t : snapshot.topics) {
                if (t.name.equals(topicName) && t.count > 0) {
                    toUs = t.lastUs - shift;
                }
            }
            if (toUs == Long.MAX_VALUE) {
                toUs = fromUs;
            }
        }

        SeriesCollector collector = new SeriesCollector(shift, fromUs, toUs, method, maxPts);
        scanTopic(file, index, topic, collector);

        StringBuilder sb = new StringBuilder();
        sb.append('{');
        appendStr(sb, "rec", file.getName());
        sb.append(',');
        appendStr(sb, "topic", topicName);
        sb.append(",\"shiftUs\":").append(shift);
        sb.append(",\"fromUs\":").append(fromUs);
        sb.append(",\"toUs\":").append(toUs);
        sb.append(",\"totalInWindow\":").append(collector.windowCount);
        sb.append(",\"numericInWindow\":").append(collector.numeric);
        sb.append(",\"points\":[");
        List<Pt> sampled = collector.points();
        for (int i = 0; i < sampled.size(); i++) {
            if (i > 0) {
                sb.append(',');
            }
            Pt pt = sampled.get(i);
            sb.append("{\"t\":").append(pt.t).append(",\"v\":").append(num(pt.v)).append('}');
        }
        sb.append("],\"ticks\":[");
        for (int i = 0; i < collector.tickCount; i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append(collector.ticks[i]);
        }
        sb.append("],\"texts\":[");
        boolean firstText = true;
        for (String text : collector.texts) {
            if (!firstText) {
                sb.append(',');
            }
            firstText = false;
            sb.append(q(text));
        }
        sb.append("],\"min\":").append(collector.numeric > 0 ? num(collector.mn) : "null");
        sb.append(",\"max\":").append(collector.numeric > 0 ? num(collector.mx) : "null");
        sb.append(",\"mean\":").append(collector.numeric > 0 ? num(collector.sum / collector.numeric) : "null");
        sb.append(",\"downsampledFrom\":").append(collector.numeric);
        sb.append('}');
        return sb.toString();
    }

    /**
     * Feeds one topic's samples to {@code consumer} in file order, with
     * bounded memory regardless of recording size: by seek when the index
     * retained offsets/columns, otherwise by a streaming scan.
     */
    private void scanTopic(File file, RecordingIndex index, RecordingIndex.TopicState topic,
                           RecordingIndex.SampleConsumer consumer) throws IOException {
        RecordingIndex.TopicSamples samples = index.samplesOf(topic);
        if (samples.gz) {
            if (!index.retentionDropped()) {
                for (int i = 0; i < samples.colCount; i++) {
                    int kind = samples.colKinds[i];
                    consumer.onSample(samples.colTimes[i], kind, samples.colValues[i],
                            samples.colValues[i] != 0.0,
                            kind == RecordingIndex.TEXT ? samples.colTexts.get(i) : null);
                }
                return;
            }
            index.streamTopic(topic.id, consumer);
            return;
        }
        if (samples.offsets != null) {
            java.io.RandomAccessFile raf = new java.io.RandomAccessFile(file, "r");
            try {
                for (int i = 0; i < samples.offsetCount; i++) {
                    RecordingIndex.Decoded d =
                            RecordingIndex.readPublishAt(raf, samples.offsets[i], topic.id);
                    if (d != null) {
                        consumer.onSample(d.timeUs, d.kind, d.numeric, d.bool, d.text);
                    }
                }
            } finally {
                raf.close();
            }
            return;
        }
        index.streamTopic(topic.id, consumer);
    }

    /**
     * Streaming series collector: window/statistics always, points reduced
     * online into at most {@code maxPts} buckets, so memory is bounded no
     * matter how many samples the window contains. (The desktop UI's LTTB
     * mode falls back to min/max here; exact LTTB needs the points, which
     * is precisely what bounded memory forbids.)
     */
    private static final class SeriesCollector implements RecordingIndex.SampleConsumer {
        private final long shift;
        private final long fromUs;
        private final long toUs;
        private final boolean mean;
        private final int buckets;
        private final Pt[] mins;
        private final Pt[] maxs;
        private final double[] sums;
        private final long[] counts;
        private final long[] firstT;
        private final boolean[] used;
        private long[] ticks = new long[64];
        int tickCount;
        final Set<String> texts = new LinkedHashSet<>();
        int windowCount;
        int numeric;
        double mn;
        double mx;
        double sum;

        SeriesCollector(long shift, long fromUs, long toUs, String method, int maxPts) {
            this.shift = shift;
            this.fromUs = fromUs;
            this.toUs = toUs;
            this.mean = "mean".equals(method);
            this.buckets = mean ? Math.max(1, maxPts) : Math.max(1, maxPts / 2);
            this.mins = new Pt[buckets];
            this.maxs = new Pt[buckets];
            this.sums = new double[buckets];
            this.counts = new long[buckets];
            this.firstT = new long[buckets];
            this.used = new boolean[buckets];
        }

        @Override
        public void onSample(long timeUs, int kind, double numericValue, boolean bool, String text) {
            long t = timeUs - shift;
            if (t < fromUs || t > toUs) {
                return;
            }
            windowCount++;
            if (kind == RecordingIndex.NUMERIC || kind == RecordingIndex.BOOL) {
                double v = kind == RecordingIndex.BOOL ? (bool ? 1.0 : 0.0) : numericValue;
                if (numeric == 0 || v < mn) {
                    mn = v;
                }
                if (numeric == 0 || v > mx) {
                    mx = v;
                }
                sum += v;
                numeric++;
                int bucket = bucketFor(t);
                if (!used[bucket]) {
                    used[bucket] = true;
                    firstT[bucket] = t;
                    mins[bucket] = new Pt(t, v);
                    maxs[bucket] = new Pt(t, v);
                } else {
                    if (v < mins[bucket].v) {
                        mins[bucket] = new Pt(t, v);
                    }
                    if (v > maxs[bucket].v) {
                        maxs[bucket] = new Pt(t, v);
                    }
                }
                sums[bucket] += v;
                counts[bucket]++;
            } else {
                if (tickCount < 5000) {
                    if (tickCount == ticks.length) {
                        long[] bigger = new long[ticks.length * 2];
                        System.arraycopy(ticks, 0, bigger, 0, tickCount);
                        ticks = bigger;
                    }
                    ticks[tickCount++] = t;
                }
                if (kind == RecordingIndex.TEXT && texts.size() < 32) {
                    texts.add(text);
                }
            }
        }

        private int bucketFor(long t) {
            long span = toUs - fromUs;
            if (span <= 0) {
                return 0;
            }
            int bucket = (int) (((double) (t - fromUs) * buckets) / (double) span);
            if (bucket < 0) {
                return 0;
            }
            return Math.min(bucket, buckets - 1);
        }

        List<Pt> points() {
            List<Pt> out = new ArrayList<>();
            for (int b = 0; b < buckets; b++) {
                if (!used[b]) {
                    continue;
                }
                if (mean) {
                    out.add(new Pt(firstT[b], sums[b] / counts[b]));
                } else if (mins[b].t == maxs[b].t) {
                    out.add(mins[b]);
                } else if (mins[b].t < maxs[b].t) {
                    out.add(mins[b]);
                    out.add(maxs[b]);
                } else {
                    out.add(maxs[b]);
                    out.add(mins[b]);
                }
            }
            return out;
        }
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
        RecordingIndex index = indexFor(file);
        RecordingIndex.TopicState topic = index.topicByName(topicName);
        if (topic == null) {
            throw new IllegalArgumentException("unknown topic: " + topicName);
        }
        final long shift = alignShift(index.snapshot(), param(params, "align"));
        final long fromUs = parseLongParam(params, "from", 0L);
        final long toUs = parseLongParam(params, "to", Long.MAX_VALUE);

        String filename = topicName.replace('/', '_') + ".csv";
        // No Content-Length: rows stream as they are scanned (bounded
        // memory); Connection: close terminates the body.
        writeRaw(out, ("HTTP/1.1 200 OK\r\n"
                + "Content-Type: text/csv; charset=utf-8\r\n"
                + "Content-Disposition: attachment; filename=\"" + filename + "\"\r\n"
                + "Connection: close\r\n\r\n").getBytes(StandardCharsets.UTF_8));
        final StringBuilder buf = new StringBuilder("time_us,value\n");
        scanTopic(file, index, topic, new RecordingIndex.SampleConsumer() {
            @Override
            public void onSample(long timeUs, int kind, double numericValue, boolean bool,
                                 String text) throws IOException {
                long t = timeUs - shift;
                if (t < fromUs || t > toUs) {
                    return;
                }
                buf.append(t).append(',');
                if (kind == RecordingIndex.NUMERIC) {
                    buf.append(num(numericValue));
                } else if (kind == RecordingIndex.BOOL) {
                    buf.append(bool ? "1" : "0");
                } else if (kind == RecordingIndex.TEXT) {
                    buf.append(csvField(text));
                }
                buf.append('\n');
                if (buf.length() > 8192) {
                    out.write(buf.toString().getBytes(StandardCharsets.UTF_8));
                    buf.setLength(0);
                }
            }
        });
        out.write(buf.toString().getBytes(StandardCharsets.UTF_8));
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

    // ---- helpers ---------------------------------------------------------------

    private static long alignShift(RecordingIndex.Snapshot p, String align) {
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
