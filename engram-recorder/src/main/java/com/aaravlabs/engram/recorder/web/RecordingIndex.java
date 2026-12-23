package com.aaravlabs.engram.recorder.web;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * A lightweight index over one recording file: topic metadata and per-topic
 * aggregates, plus a way back to each topic's samples without retaining them.
 *
 * <p>This replaces retaining a Java object per publish. At Biobuzz's real
 * publish rates a match file reaches ~320k events (and ~2M for a long
 * practice file); an object-per-sample parse of that on the Robot Controller
 * saturated CPU/heap and killed the RC app. Instead the index makes one
 * streaming pass with a hand-rolled wire-format scan (no protobuf object
 * allocation per event) and keeps only:
 *
 * <ul>
 *   <li>per-topic aggregates (count/min/max/sum/first/last/distinct texts),
 *       which is all {@code /api/state} needs, and</li>
 *   <li>for raw files, the byte offset of every publish message, so
 *       {@code /api/series} seeks straight to one topic's samples (a
 *       {@code long} per event, ~14 MB per million events); for gzipped
 *       files, which cannot be seeked, compact columnar arrays instead
 *       ({@code long[]} times + {@code double[]} values + kind bytes).</li>
 * </ul>
 *
 * <p>For a file still being written, {@link #refresh} appends: it resumes
 * from the last complete message and incorporates only new events, so the
 * live view never reparses history. All mutable state is guarded by the
 * index's own monitor; snapshots taken under it are safe to read outside.
 */
final class RecordingIndex {

    static final int NUMERIC = 0;
    static final int BOOL = 1;
    static final int TEXT = 2;
    static final int UNRECORDED = 3;

    /**
     * Hard cap on retained per-event entries (offsets or columnar samples)
     * per file: 4M entries is ~32 MB of heap. Beyond that the index drops
     * retention and the server falls back to streaming scans, so memory is
     * bounded no matter how large the recording grows -- latency scales
     * with file size, but the server can never OOM the robot.
     */
    static final int MAX_RETAINED_SAMPLES = 4_000_000;

    /** Callback for streaming one topic's samples without retaining them. */
    interface SampleConsumer {
        void onSample(long timeUs, int kind, double numeric, boolean bool, String text)
                throws IOException;
    }

    /** One decoded publish (or declaration/lifecycle marker) from the wire scan. */
    static final class Decoded {
        long timeUs;
        int kind = UNRECORDED;
        double numeric;
        boolean bool;
        String text;
    }

    static final class TopicState {
        final int id;
        String name;
        String javaType = "unknown";
        int declaredType;
        boolean declared;
        long count;
        int unrecorded;
        int numericCount;
        int boolCount;
        double numMin;
        double numMax;
        double numSum;
        long firstUs = -1;
        long lastUs = -1;
        final Set<String> sampleTexts = new LinkedHashSet<>();

        // Raw files: offsets of this topic's publish messages.
        long[] offsets = new long[16];
        int offsetCount;

        // Gzipped files: columnar samples (offsets unused).
        long[] colTimes = new long[16];
        double[] colValues = new double[16];
        byte[] colKinds = new byte[16];
        final List<String> colTexts = new ArrayList<>();
        int colCount;

        TopicState(int id, String name) {
            this.id = id;
            this.name = name;
        }

        void appendOffset(long offset) {
            if (offsetCount == offsets.length) {
                long[] bigger = new long[offsets.length * 2];
                System.arraycopy(offsets, 0, bigger, 0, offsetCount);
                offsets = bigger;
            }
            offsets[offsetCount++] = offset;
        }

        void appendSample(long t, int kind, double numeric, boolean bool, String text) {
            if (colCount == colTimes.length) {
                int n = colTimes.length * 2;
                long[] times = new long[n];
                double[] values = new double[n];
                byte[] kinds = new byte[n];
                System.arraycopy(colTimes, 0, times, 0, colCount);
                System.arraycopy(colValues, 0, values, 0, colCount);
                System.arraycopy(colKinds, 0, kinds, 0, colCount);
                colTimes = times;
                colValues = values;
                colKinds = kinds;
            }
            colTimes[colCount] = t;
            colValues[colCount] = kind == BOOL ? (bool ? 1.0 : 0.0) : numeric;
            colKinds[colCount] = (byte) kind;
            colTexts.add(text);
            colCount++;
        }

        long sampleCount() {
            return count;
        }

        /** Immutable copy of the aggregate fields, for JSON rendering outside the lock. */
        TopicSnapshot snapshot() {
            TopicSnapshot s = new TopicSnapshot();
            s.id = id;
            s.name = name;
            s.javaType = javaType;
            s.declaredType = declaredType;
            s.declared = declared;
            s.count = count;
            s.unrecorded = unrecorded;
            s.numericCount = numericCount;
            s.boolCount = boolCount;
            s.numMin = numMin;
            s.numMax = numMax;
            s.numSum = numSum;
            s.firstUs = firstUs;
            s.lastUs = lastUs;
            s.sampleTexts = new ArrayList<>(sampleTexts);
            return s;
        }
    }

    static final class TopicSnapshot {
        int id;
        String name;
        String javaType;
        int declaredType;
        boolean declared;
        long count;
        int unrecorded;
        int numericCount;
        int boolCount;
        double numMin;
        double numMax;
        double numSum;
        long firstUs;
        long lastUs;
        List<String> sampleTexts;
    }

    private final File file;
    private final boolean gz;

    // Guarded by this monitor.
    private final Map<Integer, TopicState> byId = new HashMap<>();
    private String opMode = "";
    private int formatVersion;
    private long startEpochMs;
    private long initUs = -1;
    private long startUs = -1;
    private long stopUs = -1;
    private long lastEventUs = -1;
    private long eventCount;
    private boolean truncated;
    private String truncationReason = "";
    private boolean headerDone;
    private long nextOffset;
    private long stamp = Long.MIN_VALUE;
    private long lastRefreshMs;
    private long retainedCount;
    private boolean retentionDropped;

    RecordingIndex(File file) {
        this.file = file;
        this.gz = file.getName().endsWith(".gz");
    }

    boolean isGz() {
        return gz;
    }

    long eventCount() {
        synchronized (this) {
            return eventCount;
        }
    }

    long offsetCount() {
        synchronized (this) {
            long total = 0;
            for (TopicState t : byId.values()) {
                total += t.offsetCount + t.colCount;
            }
            return total;
        }
    }

    synchronized long stamp() {
        return stamp;
    }

    /**
     * Brings the index up to date. For a raw file this parses only messages
     * appended since the last refresh; if the file shrank (replaced), it
     * resets. The caller decides freshness policy (live TTL) via
     * {@link #isFresh} before calling.
     */
    void refresh() throws IOException {
        synchronized (this) {
            if (gz) {
                refreshGz();
            } else {
                refreshRaw();
            }
            stamp = file.length() * 31L + file.lastModified();
            lastRefreshMs = System.currentTimeMillis();
        }
    }

    boolean isFresh(boolean live, long ttlMs) {
        synchronized (this) {
            if (!headerDone) {
                return false;
            }
            long currentStamp = file.length() * 31L + file.lastModified();
            if (currentStamp == stamp) {
                return true;
            }
            return live && System.currentTimeMillis() - lastRefreshMs < ttlMs;
        }
    }

    private void reset() {
        byId.clear();
        opMode = "";
        formatVersion = 0;
        startEpochMs = 0;
        initUs = -1;
        startUs = -1;
        stopUs = -1;
        lastEventUs = -1;
        eventCount = 0;
        truncated = false;
        truncationReason = "";
        headerDone = false;
        nextOffset = 0;
        retainedCount = 0;
        retentionDropped = false;
    }

    private void refreshRaw() throws IOException {
        long len = file.length();
        if (len < nextOffset) {
            reset();
        }
        if (len == nextOffset && headerDone) {
            return;
        }
        RandomAccessFile raf = new RandomAccessFile(file, "r");
        try {
            raf.seek(nextOffset);
            while (true) {
                long msgStart = nextOffset;
                byte[] payload = readFramed(raf, len);
                if (payload == null) {
                    if (len > msgStart) {
                        truncated = true;
                        truncationReason = "file ends mid-message";
                    }
                    return;
                }
                try {
                    process(payload, msgStart);
                } catch (IllegalArgumentException corrupt) {
                    truncated = true;
                    truncationReason = "unreadable event: " + corrupt.getMessage();
                    return;
                }
                nextOffset = raf.getFilePointer();
                len = file.length();
            }
        } finally {
            raf.close();
        }
    }

    private void refreshGz() throws IOException {
        long currentStamp = file.length() * 31L + file.lastModified();
        if (headerDone && currentStamp == stamp) {
            return;
        }
        reset();
        InputStream in = RecordingParser.maybeGunzip(
                new BufferedInputStream(new FileInputStream(file), 64 * 1024));
        try {
            long offset = 0;
            while (true) {
                long msgStart = offset;
                byte[] payload = readFramed(in);
                if (payload == null) {
                    if (headerDone) {
                        // Clean EOF vs mid-message is indistinguishable here;
                        // readFramed returns null only at exact EOF boundary
                        // or after a partial message, tracked via marker.
                    }
                    return;
                }
                offset += framedSize(payload);
                try {
                    process(payload, msgStart);
                } catch (IllegalArgumentException corrupt) {
                    truncated = true;
                    truncationReason = "unreadable event: " + corrupt.getMessage();
                    return;
                }
                nextOffset = offset;
            }
        } finally {
            in.close();
        }
    }

    private static int framedSize(byte[] payload) {
        return payload.length + varintSize(payload.length);
    }

    private static int varintSize(int value) {
        int n = 1;
        int v = value;
        while ((v & ~0x7F) != 0) {
            v >>>= 7;
            n++;
        }
        return n;
    }

    /** Reads one framed message from a RandomAccessFile, or null if none is complete. */
    private static byte[] readFramed(RandomAccessFile raf, long fileLen) throws IOException {
        long start = raf.getFilePointer();
        long len = 0;
        int shift = 0;
        int prefix = 0;
        boolean complete = false;
        while (prefix < 10 && start + prefix < fileLen) {
            int b = raf.read();
            if (b < 0) {
                break;
            }
            prefix++;
            len |= (long) (b & 0x7F) << shift;
            shift += 7;
            if ((b & 0x80) == 0) {
                complete = true;
                break;
            }
        }
        if (!complete || len < 0 || len > Integer.MAX_VALUE || start + prefix + len > fileLen) {
            raf.seek(start);
            return null;
        }
        byte[] payload = new byte[(int) len];
        raf.readFully(payload);
        return payload;
    }

    /** Reads one framed message from a stream, or null at clean EOF / partial tail. */
    private static byte[] readFramed(InputStream in) throws IOException {
        int first = in.read();
        if (first < 0) {
            return null;
        }
        long len = first & 0x7F;
        int shift = 7;
        int prefix = 1;
        int b = first;
        while ((b & 0x80) != 0 && prefix < 10) {
            b = in.read();
            if (b < 0) {
                return null;
            }
            prefix++;
            len |= (long) (b & 0x7F) << shift;
            shift += 7;
        }
        if (len < 0 || len > Integer.MAX_VALUE) {
            return null;
        }
        byte[] payload = new byte[(int) len];
        int off = 0;
        while (off < len) {
            int n = in.read(payload, off, (int) len - off);
            if (n < 0) {
                return null;
            }
            off += n;
        }
        return payload;
    }

    private void process(byte[] payload, long msgOffset) {
        Cursor c = new Cursor(payload);
        if (!headerDone) {
            while (c.hasNext()) {
                int field = c.field();
                int wire = c.wire();
                switch (field) {
                    case 1:
                        formatVersion = (int) c.varint();
                        break;
                    case 2:
                        opMode = c.string();
                        break;
                    case 3:
                        startEpochMs = c.varint();
                        break;
                    default:
                        c.skip(wire);
                        break;
                }
            }
            headerDone = true;
            return;
        }
        long t = 0;
        Decoded decoded = null;
        int publishTopicId = -1;
        while (c.hasNext()) {
            int field = c.field();
            int wire = c.wire();
            switch (field) {
                case 1:
                    t = c.varint();
                    break;
                case 2: {
                    Cursor inner = c.embedded();
                    int type = 0;
                    while (inner.hasNext()) {
                        int f2 = inner.field();
                        int w2 = inner.wire();
                        if (f2 == 1) {
                            type = (int) inner.varint();
                        } else {
                            inner.skip(w2);
                        }
                    }
                    if (type == 0) {
                        initUs = t;
                    } else if (type == 1) {
                        startUs = t;
                    } else if (type == 2) {
                        stopUs = t;
                    }
                    break;
                }
                case 3: {
                    Cursor inner = c.embedded();
                    // Proto3 omits default-valued fields: topic_id 0 never
                    // appears on the wire, so absence means id 0 -- treating
                    // it as "missing" dropped the first topic of every file.
                    int id = 0;
                    String name = "topic-?";
                    String javaType = "unknown";
                    int valueType = 0;
                    while (inner.hasNext()) {
                        int f2 = inner.field();
                        int w2 = inner.wire();
                        switch (f2) {
                            case 1:
                                id = (int) inner.varint();
                                break;
                            case 2:
                                name = inner.string();
                                break;
                            case 3:
                                javaType = inner.string();
                                break;
                            case 4:
                                valueType = (int) inner.varint();
                                break;
                            default:
                                inner.skip(w2);
                                break;
                        }
                    }
                    if (id >= 0) {
                        TopicState topic = topicFor(id, name);
                        topic.name = name;
                        topic.javaType = javaType;
                        topic.declaredType = valueType;
                        topic.declared = true;
                    }
                    break;
                }
                case 4: {
                    Cursor inner = c.embedded();
                    decoded = new Decoded();
                    decoded.timeUs = t;
                    publishTopicId = readPublish(inner, decoded);
                    break;
                }
                default:
                    c.skip(wire);
                    break;
            }
        }
        eventCount++;
        lastEventUs = Math.max(lastEventUs, t);
        if (decoded != null) {
            // Field order is not guaranteed; the outer timestamp wins.
            decoded.timeUs = t;
        }
        if (decoded != null && publishTopicId >= 0) {
            TopicState topic = topicFor(publishTopicId, "topic-" + publishTopicId);
            applySample(topic, decoded, msgOffset);
        }
    }

    private void applySample(TopicState topic, Decoded d, long msgOffset) {
        topic.count++;
        if (d.timeUs < topic.firstUs || topic.firstUs < 0) {
            topic.firstUs = d.timeUs;
        }
        if (d.timeUs > topic.lastUs) {
            topic.lastUs = d.timeUs;
        }
        switch (d.kind) {
            case NUMERIC:
                if (topic.numericCount == 0) {
                    topic.numMin = topic.numMax = d.numeric;
                } else {
                    topic.numMin = Math.min(topic.numMin, d.numeric);
                    topic.numMax = Math.max(topic.numMax, d.numeric);
                }
                topic.numSum += d.numeric;
                topic.numericCount++;
                break;
            case BOOL:
                topic.boolCount++;
                topic.numSum += d.bool ? 1.0 : 0.0;
                break;
            case TEXT:
                if (topic.sampleTexts.size() < 8 && d.text != null) {
                    topic.sampleTexts.add(d.text);
                }
                break;
            default:
                topic.unrecorded++;
                break;
        }
        if (!retentionDropped) {
            if (retainedCount >= MAX_RETAINED_SAMPLES) {
                dropRetention();
            } else if (gz) {
                topic.appendSample(d.timeUs, d.kind, d.numeric, d.bool, d.text);
                retainedCount++;
            } else {
                topic.appendOffset(msgOffset);
                retainedCount++;
            }
        }
    }

    /** Frees all retained per-event data; aggregates (O(topics)) are kept. */
    private void dropRetention() {
        retentionDropped = true;
        retainedCount = 0;
        for (TopicState t : byId.values()) {
            t.offsets = null;
            t.offsetCount = 0;
            t.colTimes = null;
            t.colValues = null;
            t.colKinds = null;
            t.colTexts.clear();
            t.colCount = 0;
        }
    }

    boolean retentionDropped() {
        synchronized (this) {
            return retentionDropped;
        }
    }

    private TopicState topicFor(int id, String name) {
        TopicState topic = byId.get(id);
        if (topic == null) {
            topic = new TopicState(id, name);
            byId.put(id, topic);
        }
        return topic;
    }

    // ---- snapshots for the server -------------------------------------------

    static final class Snapshot {
        String opMode;
        int formatVersion;
        long startEpochMs;
        long initUs;
        long startUs;
        long stopUs;
        long lastEventUs;
        long eventCount;
        boolean truncated;
        String truncationReason;
        List<TopicSnapshot> topics;
    }

    Snapshot snapshot() {
        synchronized (this) {
            Snapshot s = new Snapshot();
            s.opMode = opMode;
            s.formatVersion = formatVersion;
            s.startEpochMs = startEpochMs;
            s.initUs = initUs;
            s.startUs = startUs;
            s.stopUs = stopUs;
            s.lastEventUs = lastEventUs;
            s.eventCount = eventCount;
            s.truncated = truncated;
            s.truncationReason = truncationReason;
            List<TopicState> states = new ArrayList<>(byId.values());
            Collections.sort(states, (a, b) -> Integer.compare(a.id, b.id));
            s.topics = new ArrayList<>(states.size());
            for (TopicState t : states) {
                s.topics.add(t.snapshot());
            }
            return s;
        }
    }

    long durationUs() {
        synchronized (this) {
            long end = stopUs >= 0 ? stopUs : lastEventUs;
            long begin = startUs >= 0 ? startUs : initUs;
            return (end < 0 || begin < 0) ? -1 : end - begin;
        }
    }

    TopicState topicByName(String name) {
        synchronized (this) {
            for (TopicState t : byId.values()) {
                if (t.name.equals(name)) {
                    return t;
                }
            }
            return null;
        }
    }

    /** Per-topic sample offsets (raw) or count (gz), captured under the lock. */
    static final class TopicSamples {
        long[] offsets;
        int offsetCount;
        long[] colTimes;
        double[] colValues;
        byte[] colKinds;
        List<String> colTexts;
        int colCount;
        boolean gz;
    }

    TopicSamples samplesOf(TopicState topic) {
        synchronized (this) {
            TopicSamples s = new TopicSamples();
            s.gz = gz;
            s.offsets = topic.offsets;
            s.offsetCount = topic.offsetCount;
            s.colTimes = topic.colTimes;
            s.colValues = topic.colValues;
            s.colKinds = topic.colKinds;
            s.colTexts = topic.colTexts;
            s.colCount = topic.colCount;
            return s;
        }
    }

    /**
     * Visits one raw publish message at {@code offset} in {@code rawFile}:
     * returns the decoded sample if it is a publish for {@code topicId},
     * else null. Used by the server to read one topic's samples by seek.
     */
    static Decoded readPublishAt(RandomAccessFile raf, long offset, int topicId) throws IOException {
        raf.seek(offset);
        long len = 0;
        int shift = 0;
        int prefix = 0;
        while (prefix < 10) {
            int b = raf.read();
            if (b < 0) {
                return null;
            }
            prefix++;
            len |= (long) (b & 0x7F) << shift;
            shift += 7;
            if ((b & 0x80) == 0) {
                break;
            }
            if (prefix == 10) {
                return null;
            }
        }
        if (len < 0 || len > Integer.MAX_VALUE) {
            return null;
        }
        byte[] payload = new byte[(int) len];
        raf.readFully(payload);
        Decoded decoded = new Decoded();
        int foundId = decodePublishMessage(payload, decoded);
        if (foundId != topicId) {
            return null;
        }
        return decoded;
    }

    /**
     * Decodes one RecordingEvent payload; if it is a publish, fills
     * {@code out} (timestamp included) and returns the topic id, else -1.
     */
    static int decodePublishMessage(byte[] payload, Decoded out) {
        out.kind = UNRECORDED;
        out.numeric = 0;
        out.bool = false;
        out.text = null;
        Cursor c = new Cursor(payload);
        long t = 0;
        int foundId = -1;
        boolean isPublish = false;
        while (c.hasNext()) {
            int field = c.field();
            int wire = c.wire();
            if (field == 1) {
                t = c.varint();
            } else if (field == 4) {
                foundId = readPublish(c.embedded(), out);
                isPublish = true;
            } else {
                c.skip(wire);
            }
        }
        if (!isPublish) {
            return -1;
        }
        out.timeUs = t;
        return foundId;
    }

    /**
     * Streams every sample of one topic from the start of the file, in file
     * order, retaining nothing. This is the fallback when per-event
     * retention was dropped for scale: O(file size) time, O(1) memory.
     * Works for raw and gzipped files.
     */
    void streamTopic(int topicId, SampleConsumer consumer) throws IOException {
        Decoded decoded = new Decoded();
        int[] idHolder = new int[1];
        if (gz) {
            InputStream in = RecordingParser.maybeGunzip(
                    new BufferedInputStream(new FileInputStream(file), 64 * 1024));
            try {
                byte[] payload;
                boolean first = true;
                while ((payload = readFramed(in)) != null) {
                    if (first) {
                        first = false;
                        continue;
                    }
                    deliver(payload, topicId, decoded, idHolder, consumer);
                }
            } finally {
                in.close();
            }
        } else {
            RandomAccessFile raf = new RandomAccessFile(file, "r");
            try {
                long len = raf.length();
                boolean first = true;
                while (raf.getFilePointer() < len) {
                    byte[] payload = readFramed(raf, len);
                    if (payload == null) {
                        return;
                    }
                    if (first) {
                        first = false;
                        continue;
                    }
                    deliver(payload, topicId, decoded, idHolder, consumer);
                    len = raf.length();
                }
            } finally {
                raf.close();
            }
        }
    }

    private static void deliver(byte[] payload, int topicId, Decoded decoded,
                                int[] idHolder, SampleConsumer consumer) throws IOException {
        idHolder[0] = decodePublishMessage(payload, decoded);
        if (idHolder[0] == topicId) {
            consumer.onSample(decoded.timeUs, decoded.kind, decoded.numeric,
                    decoded.bool, decoded.text);
        }
    }

    /**
     * Decodes a TopicPublish embedded message body into {@code out} and
     * returns its topic id. Field order in the wrapper is irrelevant because
     * the caller sets timeUs from the outer event afterwards if needed;
     * here the inner cursor is a publish body.
     */
    private static int readPublish(Cursor inner, Decoded out) {
        // As above: an absent topic_id field is topic 0, not a malformed publish.
        int topicId = 0;
        while (inner.hasNext()) {
            int field = inner.field();
            int wire = inner.wire();
            switch (field) {
                case 1:
                    topicId = (int) inner.varint();
                    break;
                case 2:
                    readValue(inner.embedded(), out);
                    break;
                default:
                    inner.skip(wire);
                    break;
            }
        }
        return topicId;
    }

    private static void readValue(Cursor v, Decoded out) {
        while (v.hasNext()) {
            int field = v.field();
            int wire = v.wire();
            switch (field) {
                case 1: { // double, wire type 1 (64-bit)
                    long bits = v.fixed64();
                    out.kind = NUMERIC;
                    out.numeric = Double.longBitsToDouble(bits);
                    break;
                }
                case 2: { // float, wire type 5 (32-bit)
                    int bits = v.fixed32();
                    out.kind = NUMERIC;
                    out.numeric = Float.intBitsToFloat(bits);
                    break;
                }
                case 3: { // sint32 zigzag
                    long zz = v.varint();
                    out.kind = NUMERIC;
                    out.numeric = (zz >>> 1) ^ -(zz & 1);
                    break;
                }
                case 4: { // sint64 zigzag
                    long zz = v.varint();
                    out.kind = NUMERIC;
                    out.numeric = (double) ((zz >>> 1) ^ -(zz & 1));
                    break;
                }
                case 5:
                    out.kind = BOOL;
                    out.bool = v.varint() != 0;
                    out.numeric = out.bool ? 1.0 : 0.0;
                    break;
                case 6:
                    out.kind = TEXT;
                    out.text = v.string();
                    break;
                case 7:
                    out.kind = TEXT;
                    out.text = v.string();
                    break;
                default:
                    v.skip(wire);
                    break;
            }
        }
    }

    /** Minimal protobuf wire cursor over one message payload (sub-cursors share the buffer). */
    static final class Cursor {
        private final byte[] buf;
        private final int end;
        private int pos;
        private int field;
        private int wire;

        Cursor(byte[] buf) {
            this(buf, 0, buf.length);
        }

        private Cursor(byte[] buf, int pos, int end) {
            this.buf = buf;
            this.pos = pos;
            this.end = end;
        }

        boolean hasNext() {
            return pos < end;
        }

        /** Reads the next tag; call {@link #field()}/{@link #wire()} after. */
        int field() {
            long tag = varint();
            field = (int) (tag >>> 3);
            wire = (int) (tag & 7);
            return field;
        }

        int wire() {
            return wire;
        }

        long varint() {
            long result = 0;
            int shift = 0;
            while (pos < end && shift < 70) {
                int b = buf[pos++] & 0xFF;
                result |= (long) (b & 0x7F) << shift;
                if ((b & 0x80) == 0) {
                    return result;
                }
                shift += 7;
            }
            throw new IllegalArgumentException("truncated varint");
        }

        String string() {
            long len = varint();
            if (len < 0 || len > end - pos) {
                throw new IllegalArgumentException("truncated string");
            }
            String s = new String(buf, pos, (int) len, StandardCharsets.UTF_8);
            pos += (int) len;
            return s;
        }

        Cursor embedded() {
            long len = varint();
            if (len < 0 || len > end - pos) {
                throw new IllegalArgumentException("truncated embedded message");
            }
            Cursor sub = new Cursor(buf, pos, pos + (int) len);
            pos += (int) len;
            return sub;
        }

        long fixed64() {
            if (end - pos < 8) {
                throw new IllegalArgumentException("truncated fixed64");
            }
            long v = 0;
            for (int i = 0; i < 8; i++) {
                v |= (long) (buf[pos + i] & 0xFF) << (8 * i);
            }
            pos += 8;
            return v;
        }

        int fixed32() {
            if (end - pos < 4) {
                throw new IllegalArgumentException("truncated fixed32");
            }
            int v = 0;
            for (int i = 0; i < 4; i++) {
                v |= (buf[pos + i] & 0xFF) << (8 * i);
            }
            pos += 4;
            return v;
        }

        void skip(int wireType) {
            switch (wireType) {
                case 0:
                    varint();
                    break;
                case 1:
                    fixed64();
                    break;
                case 2: {
                    long len = varint();
                    if (len < 0 || len > end - pos) {
                        throw new IllegalArgumentException("truncated length-delimited field");
                    }
                    pos += (int) len;
                    break;
                }
                case 5:
                    fixed32();
                    break;
                default:
                    throw new IllegalArgumentException("unsupported wire type " + wireType);
            }
        }
    }
}
