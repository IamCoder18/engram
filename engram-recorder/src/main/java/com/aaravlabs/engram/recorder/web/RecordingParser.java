package com.aaravlabs.engram.recorder.web;

import com.aaravlabs.engram.proto.EngramProto;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.zip.GZIPInputStream;

/**
 * Streaming reader for one {@code .engram} file, used by {@link EngramWebServer}.
 *
 * <p>Deliberately bounded and forgiving: a file still being written, or one
 * truncated by a crash, is read up to the last complete message and flagged
 * truncated rather than rejected -- the same semantics as the desktop Go
 * reader. Only the recording currently being inspected is ever held in
 * memory, and the server evicts it when the selection changes.
 *
 * <p>Written against Java 8-era APIs ({@code java.io.File}, no
 * {@code java.nio.file}) so it runs on the API 24 Robot Controller.
 */
final class RecordingParser {

    static final int NUMERIC = 0;
    static final int BOOL = 1;
    static final int TEXT = 2;
    static final int UNRECORDED = 3;

    static final class Sample {
        final long timeUs;
        final int kind;
        final double numeric;
        final boolean bool;
        final String text;

        private Sample(long timeUs, int kind, double numeric, boolean bool, String text) {
            this.timeUs = timeUs;
            this.kind = kind;
            this.numeric = numeric;
            this.bool = bool;
            this.text = text;
        }

        static Sample numeric(long t, double v) {
            return new Sample(t, NUMERIC, v, false, null);
        }

        static Sample bool(long t, boolean v) {
            return new Sample(t, BOOL, v ? 1.0 : 0.0, v, null);
        }

        static Sample text(long t, String v) {
            return new Sample(t, TEXT, 0.0, false, v);
        }

        static Sample unrecorded(long t) {
            return new Sample(t, UNRECORDED, 0.0, false, null);
        }
    }

    static final class Topic {
        final int id;
        final String name;
        final String javaType;
        final EngramProto.ValueType declaredType;
        boolean declared;
        final List<Sample> samples = new ArrayList<>();

        Topic(int id, String name, String javaType, EngramProto.ValueType declaredType, boolean declared) {
            this.id = id;
            this.name = name;
            this.javaType = javaType;
            this.declaredType = declaredType;
            this.declared = declared;
        }

        int publishCount() {
            return samples.size();
        }

        long firstTimeUs() {
            return samples.isEmpty() ? -1 : samples.get(0).timeUs;
        }

        long lastTimeUs() {
            return samples.isEmpty() ? -1 : samples.get(samples.size() - 1).timeUs;
        }

        int unrecordedCount() {
            int n = 0;
            for (Sample s : samples) {
                if (s.kind == UNRECORDED) {
                    n++;
                }
            }
            return n;
        }
    }

    static final class Parsed {
        String opMode = "";
        int formatVersion;
        long startEpochMs;
        final List<Topic> topics = new ArrayList<>();
        final Map<String, Topic> byName = new HashMap<>();
        long initUs = -1;
        long startUs = -1;
        long stopUs = -1;
        long lastEventUs = -1;
        int eventCount;
        boolean truncated;
        String truncationReason = "";

        long durationUs() {
            long end = stopUs >= 0 ? stopUs : lastEventUs;
            long begin = startUs >= 0 ? startUs : initUs;
            if (end < 0 || begin < 0) {
                return -1;
            }
            return end - begin;
        }

        Topic topic(String name) {
            return byName.get(name);
        }
    }

    /** Header fields, readable from the first framed message alone. */
    static final class Header {
        String opMode = "";
        int formatVersion;
        long startEpochMs;
    }

    private RecordingParser() {
    }

    static Parsed parse(File file) throws IOException {
        byte[] data;
        try (InputStream in = maybeGunzip(new BufferedInputStream(new FileInputStream(file), 64 * 1024))) {
            data = readAll(in);
        }
        if (data.length == 0) {
            throw new IOException("empty recording: " + file.getName());
        }
        Parsed out = new Parsed();
        Map<Integer, Topic> topicsById = new HashMap<>();
        int offset = 0;
        boolean first = true;
        while (offset < data.length) {
            long[] len = readVarint(data, offset);
            if (len == null) {
                out.truncated = true;
                out.truncationReason = "file ends mid-message";
                break;
            }
            int prefixLen = (int) len[1];
            long msgLen = len[0];
            if (msgLen < 0 || msgLen > Integer.MAX_VALUE || offset + prefixLen + msgLen > data.length) {
                out.truncated = true;
                out.truncationReason = "file ends mid-message";
                break;
            }
            int start = offset + prefixLen;
            int end = start + (int) msgLen;
            try {
                if (first) {
                    EngramProto.RecordingHeader header = EngramProto.RecordingHeader.parseFrom(
                            com.google.protobuf.CodedInputStream.newInstance(data, start, (int) msgLen));
                    out.opMode = header.getOpmodeName();
                    out.formatVersion = header.getFormatVersion();
                    out.startEpochMs = header.getStartEpochMs();
                } else {
                    EngramProto.RecordingEvent e = EngramProto.RecordingEvent.parseFrom(
                            com.google.protobuf.CodedInputStream.newInstance(data, start, (int) msgLen));
                    apply(out, topicsById, e);
                    out.eventCount++;
                    out.lastEventUs = Math.max(out.lastEventUs, e.getRelTimeUs());
                }
            } catch (com.google.protobuf.InvalidProtocolBufferException ex) {
                if (first) {
                    throw new IOException("not a valid engram recording: " + file.getName(), ex);
                }
                out.truncated = true;
                out.truncationReason = "unreadable event: " + ex.getMessage();
                break;
            }
            first = false;
            offset = end;
        }
        if (first) {
            throw new IOException("not a valid engram recording: " + file.getName());
        }
        List<Integer> ids = new ArrayList<>(new TreeSet<>(topicsById.keySet()));
        Collections.sort(ids);
        for (Integer id : ids) {
            Topic t = topicsById.get(id);
            Collections.sort(t.samples, new Comparator<Sample>() {
                @Override
                public int compare(Sample a, Sample b) {
                    return Long.compare(a.timeUs, b.timeUs);
                }
            });
            out.topics.add(t);
            out.byName.put(t.name, t);
        }
        return out;
    }

    private static void apply(Parsed out, Map<Integer, Topic> topicsById, EngramProto.RecordingEvent e) {
        long t = e.getRelTimeUs();
        switch (e.getEventCase()) {
            case LIFECYCLE:
                switch (e.getLifecycle().getType()) {
                    case LIFECYCLE_INIT:
                        out.initUs = t;
                        break;
                    case LIFECYCLE_START:
                        out.startUs = t;
                        break;
                    case LIFECYCLE_STOP:
                        out.stopUs = t;
                        break;
                    default:
                        break;
                }
                break;
            case TOPIC_DECLARATION: {
                EngramProto.TopicDeclaration d = e.getTopicDeclaration();
                Topic topic = topicsById.get(d.getTopicId());
                if (topic == null) {
                    topicsById.put(d.getTopicId(), new Topic(d.getTopicId(), d.getName(),
                            d.getJavaType(), d.getValueType(), true));
                } else {
                    // Re-declaration under the same id: latest declaration wins,
                    // matching the desktop reader.
                    topicsById.put(d.getTopicId(), new Topic(d.getTopicId(), d.getName(),
                            d.getJavaType(), d.getValueType(), true));
                    topicsById.get(d.getTopicId()).samples.addAll(topic.samples);
                }
                break;
            }
            case PUBLISH: {
                int id = e.getPublish().getTopicId();
                Topic topic = topicsById.get(id);
                if (topic == null) {
                    topic = new Topic(id, "topic-" + id, "unknown",
                            EngramProto.ValueType.VALUE_TYPE_UNSPECIFIED, false);
                    topicsById.put(id, topic);
                }
                topic.samples.add(decode(t, e.getPublish().getValue()));
                break;
            }
            default:
                break;
        }
    }

    private static Sample decode(long t, EngramProto.TopicValue value) {
        if (value == null) {
            return Sample.unrecorded(t);
        }
        switch (value.getValCase()) {
            case DOUBLE_VAL:
                return Sample.numeric(t, value.getDoubleVal());
            case FLOAT_VAL:
                return Sample.numeric(t, value.getFloatVal());
            case INT32_VAL:
                return Sample.numeric(t, value.getInt32Val());
            case INT64_VAL:
                return Sample.numeric(t, (double) value.getInt64Val());
            case BOOL_VAL:
                return Sample.bool(t, value.getBoolVal());
            case STRING_VAL:
                return Sample.text(t, value.getStringVal());
            case BYTES_VAL:
                return Sample.text(t, new String(value.getBytesVal().toByteArray(), StandardCharsets.UTF_8));
            default:
                return Sample.unrecorded(t);
        }
    }

    /** Reads only the header message; returns null if it cannot be read. Cheap enough to call per listing. */
    static Header readHeader(File file) {
        try (InputStream in = maybeGunzip(new BufferedInputStream(new FileInputStream(file), 64 * 1024))) {
            int len = 0;
            int shift = 0;
            int b;
            int count = 0;
            while ((b = in.read()) >= 0 && count < 5) {
                count++;
                len |= (b & 0x7F) << shift;
                shift += 7;
                if ((b & 0x80) == 0) {
                    break;
                }
            }
            if (count == 0 || len < 0 || len > 1024 * 1024) {
                return null;
            }
            byte[] payload = new byte[len];
            int off = 0;
            while (off < len) {
                int n = in.read(payload, off, len - off);
                if (n < 0) {
                    return null;
                }
                off += n;
            }
            EngramProto.RecordingHeader header = EngramProto.RecordingHeader.parseFrom(payload);
            Header h = new Header();
            h.opMode = header.getOpmodeName();
            h.formatVersion = header.getFormatVersion();
            h.startEpochMs = header.getStartEpochMs();
            return h;
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    /** Returns {value, bytesConsumed}, or null if the varint is incomplete or absurd. */
    static long[] readVarint(byte[] data, int offset) {
        long result = 0;
        int shift = 0;
        for (int i = 0; i < 10 && offset + i < data.length; i++) {
            int b = data[offset + i] & 0xFF;
            result |= (long) (b & 0x7F) << shift;
            if ((b & 0x80) == 0) {
                return new long[]{result, i + 1};
            }
            shift += 7;
        }
        return null;
    }

    static InputStream maybeGunzip(InputStream in) throws IOException {
        if (!in.markSupported()) {
            in = new BufferedInputStream(in, 64 * 1024);
        }
        in.mark(2);
        int b0 = in.read();
        int b1 = in.read();
        in.reset();
        if (b0 == 0x1f && b1 == 0x8b) {
            return new GZIPInputStream(in, 64 * 1024);
        }
        return in;
    }

    static byte[] readAll(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream(64 * 1024);
        byte[] buf = new byte[64 * 1024];
        int n;
        while ((n = in.read(buf)) >= 0) {
            out.write(buf, 0, n);
        }
        return out.toByteArray();
    }

    /**
     * Offset-based tail of a recording that may still be growing. {@link #next()}
     * returns the next complete event, or null when no complete message is
     * available yet; the offset only advances past complete messages, so a
     * partially flushed tail is simply retried on the next poll.
     */
    static final class TailReader implements Closeable {
        private final RandomAccessFile raf;
        private long offset;
        private boolean headerSkipped;
        private final Map<Integer, String> topicNames = new HashMap<>();

        TailReader(File file) throws IOException {
            this.raf = new RandomAccessFile(file, "r");
        }

        String topicName(int id) {
            String name = topicNames.get(id);
            return name != null ? name : "topic-" + id;
        }

        EngramProto.RecordingEvent next() throws IOException {
            while (true) {
                long fileLen = raf.length();
                if (offset >= fileLen) {
                    return null;
                }
                long start = offset;
                raf.seek(start);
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
                if (!complete || len < 0 || len > Integer.MAX_VALUE
                        || start + prefix + len > fileLen) {
                    return null;
                }
                byte[] payload = new byte[(int) len];
                raf.readFully(payload);
                offset = start + prefix + len;
                try {
                    if (!headerSkipped) {
                        headerSkipped = true;
                        continue;
                    }
                    EngramProto.RecordingEvent e = EngramProto.RecordingEvent.parseFrom(payload);
                    if (e.getEventCase() == EngramProto.RecordingEvent.EventCase.TOPIC_DECLARATION) {
                        topicNames.put(e.getTopicDeclaration().getTopicId(),
                                e.getTopicDeclaration().getName());
                    }
                    return e;
                } catch (com.google.protobuf.InvalidProtocolBufferException ex) {
                    // Skip a corrupt message rather than wedging the tail.
                    // Loop, don't recurse: a run of corrupt messages must
                    // not grow the stack (an Error here kills the RC app).
                    headerSkipped = true;
                    continue;
                }
            }
        }

        @Override
        public void close() throws IOException {
            raf.close();
        }
    }
}
