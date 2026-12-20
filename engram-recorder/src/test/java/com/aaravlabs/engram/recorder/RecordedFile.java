package com.aaravlabs.engram.recorder;

import com.aaravlabs.engram.proto.EngramProto;

import java.io.BufferedInputStream;
import java.io.EOFException;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.zip.GZIPInputStream;

/**
 * Test-only reader for recordings written by the recorder under test.
 *
 * <p>This replaces the former {@code engram-replay} module as a test
 * dependency when the desktop CLI moved to Go ({@code engram-cli}): the
 * recorder tests still verify writer output with an independent parser that
 * reads the delimited protobuf stream directly (transparent gzip, truncated
 * tail read up to the last complete event), rather than trusting the
 * recorder's own view of what it wrote. It implements only the slice of the
 * old reader API these tests use; it is not a query API.
 */
final class RecordedFile {

    /** Sentinel for a publish whose TopicValue carried no field. */
    static final Object UNRECORDED = new Object() {
        @Override
        public String toString() {
            return "<unrecorded>";
        }
    };

    static final class Sample {
        private final long timeUs;
        private final Object value;

        Sample(long timeUs, Object value) {
            this.timeUs = timeUs;
            this.value = value;
        }

        long timeUs() {
            return timeUs;
        }

        Object value() {
            return value;
        }

        boolean hasValue() {
            return value != UNRECORDED;
        }
    }

    static final class Topic {
        private final int id;
        private final String name;
        private final String javaType;
        private final EngramProto.ValueType declaredValueType;
        private final int publishCount;
        private final long firstTimeUs;
        private final long lastTimeUs;
        private final int unrecordedCount;
        private final boolean declared;

        Topic(int id, String name, String javaType, EngramProto.ValueType declaredValueType,
              int publishCount, long firstTimeUs, long lastTimeUs, int unrecordedCount,
              boolean declared) {
            this.id = id;
            this.name = name;
            this.javaType = javaType;
            this.declaredValueType = declaredValueType;
            this.publishCount = publishCount;
            this.firstTimeUs = firstTimeUs;
            this.lastTimeUs = lastTimeUs;
            this.unrecordedCount = unrecordedCount;
            this.declared = declared;
        }

        int id() {
            return id;
        }

        String name() {
            return name;
        }

        String javaType() {
            return javaType;
        }

        EngramProto.ValueType declaredValueType() {
            return declaredValueType;
        }

        int publishCount() {
            return publishCount;
        }

        long firstTimeUs() {
            return firstTimeUs;
        }

        long lastTimeUs() {
            return lastTimeUs;
        }

        int unrecordedCount() {
            return unrecordedCount;
        }

        boolean isDeclared() {
            return declared;
        }

        @Override
        public String toString() {
            return "Topic{id=" + id + ", name=" + name + ", publishes=" + publishCount + "}";
        }
    }

    static final class Stats {
        private final int publishCount;
        private final int numericCount;
        private final int unrecordedCount;
        private final double min;
        private final double max;
        private final double sum;

        Stats(int publishCount, int numericCount, int unrecordedCount,
              double min, double max, double sum) {
            this.publishCount = publishCount;
            this.numericCount = numericCount;
            this.unrecordedCount = unrecordedCount;
            this.min = min;
            this.max = max;
            this.sum = sum;
        }

        int publishCount() {
            return publishCount;
        }

        int numericCount() {
            return numericCount;
        }

        int unrecordedCount() {
            return unrecordedCount;
        }

        Optional<Double> min() {
            return numericCount == 0 ? Optional.empty() : Optional.of(min);
        }

        Optional<Double> max() {
            return numericCount == 0 ? Optional.empty() : Optional.of(max);
        }

        Optional<Double> mean() {
            return numericCount == 0 ? Optional.empty() : Optional.of(sum / numericCount);
        }
    }

    /** Minimal completeness view, sufficient for the soak test's assertion. */
    static final class Capture {
        private final boolean complete;

        Capture(boolean complete) {
            this.complete = complete;
        }

        boolean isComplete() {
            return complete;
        }

        @Override
        public String toString() {
            return "Capture{complete=" + complete + "}";
        }
    }

    private final EngramProto.RecordingHeader header;
    private final List<EngramProto.RecordingEvent> events;
    private final List<Topic> topics;
    private final Map<String, Topic> byName = new HashMap<>();
    private final Map<Integer, List<Sample>> seriesById = new HashMap<>();
    private final long initTimeUs;
    private final long startTimeUs;
    private final long stopTimeUs;
    private final boolean truncated;

    private RecordedFile(EngramProto.RecordingHeader header,
                         List<EngramProto.RecordingEvent> events,
                         List<Topic> topics,
                         Map<Integer, List<Sample>> seriesById,
                         long initTimeUs, long startTimeUs, long stopTimeUs,
                         boolean truncated) {
        this.header = header;
        this.events = events;
        this.topics = topics;
        this.seriesById.putAll(seriesById);
        for (Topic t : topics) {
            byName.put(t.name(), t);
        }
        this.initTimeUs = initTimeUs;
        this.startTimeUs = startTimeUs;
        this.stopTimeUs = stopTimeUs;
        this.truncated = truncated;
    }

    static RecordedFile read(File file) throws IOException {
        try (InputStream raw = new BufferedInputStream(new FileInputStream(file), 64 * 1024)) {
            return read(raw);
        }
    }

    static RecordedFile read(Path path) throws IOException {
        try (InputStream raw = new BufferedInputStream(Files.newInputStream(path), 64 * 1024)) {
            return read(raw);
        }
    }

    private static RecordedFile read(InputStream in) throws IOException {
        InputStream stream = maybeGunzip(in);

        EngramProto.RecordingHeader header;
        try {
            header = EngramProto.RecordingHeader.parseDelimitedFrom(stream);
        } catch (EOFException | com.google.protobuf.InvalidProtocolBufferException e) {
            throw new IOException("not a valid engram recording: header unreadable", e);
        }
        if (header == null) {
            throw new IOException("not a valid engram recording: empty");
        }

        List<EngramProto.RecordingEvent> events = new ArrayList<>();
        boolean truncated = false;
        try {
            EngramProto.RecordingEvent event;
            while ((event = EngramProto.RecordingEvent.parseDelimitedFrom(stream)) != null) {
                events.add(event);
            }
        } catch (EOFException | com.google.protobuf.InvalidProtocolBufferException
                 | IndexOutOfBoundsException e) {
            truncated = true;
        }
        return build(header, events, truncated);
    }

    private static InputStream maybeGunzip(InputStream in) throws IOException {
        in.mark(2);
        int b0 = in.read();
        int b1 = in.read();
        in.reset();
        if (b0 == 0x1f && b1 == 0x8b) {
            return new GZIPInputStream(in, 64 * 1024);
        }
        return in;
    }

    private static RecordedFile build(EngramProto.RecordingHeader header,
                                      List<EngramProto.RecordingEvent> events,
                                      boolean truncated) {
        Map<Integer, EngramProto.TopicDeclaration> declarations = new HashMap<>();
        Map<Integer, List<Sample>> perTopic = new HashMap<>();
        long init = -1;
        long start = -1;
        long stop = -1;

        for (EngramProto.RecordingEvent e : events) {
            long t = e.getRelTimeUs();
            switch (e.getEventCase()) {
                case LIFECYCLE:
                    switch (e.getLifecycle().getType()) {
                        case LIFECYCLE_INIT:
                            init = t;
                            break;
                        case LIFECYCLE_START:
                            start = t;
                            break;
                        case LIFECYCLE_STOP:
                            stop = t;
                            break;
                        default:
                            break;
                    }
                    break;
                case TOPIC_DECLARATION:
                    declarations.put(e.getTopicDeclaration().getTopicId(), e.getTopicDeclaration());
                    break;
                case PUBLISH:
                    int id = e.getPublish().getTopicId();
                    perTopic.computeIfAbsent(id, k -> new ArrayList<>())
                            .add(new Sample(t, decode(e.getPublish().getValue())));
                    break;
                default:
                    break;
            }
        }

        Map<Integer, List<Sample>> series = new HashMap<>();
        for (Map.Entry<Integer, List<Sample>> entry : perTopic.entrySet()) {
            List<Sample> sorted = new ArrayList<>(entry.getValue());
            sorted.sort(Comparator.comparingLong(Sample::timeUs));
            series.put(entry.getKey(), sorted);
        }

        int maxId = -1;
        for (int id : declarations.keySet()) {
            maxId = Math.max(maxId, id);
        }
        for (int id : series.keySet()) {
            maxId = Math.max(maxId, id);
        }

        List<Topic> topics = new ArrayList<>();
        for (int id = 0; id <= maxId; id++) {
            EngramProto.TopicDeclaration d = declarations.get(id);
            List<Sample> samples = series.get(id);
            if (d == null && samples == null) {
                continue;
            }
            int count = samples == null ? 0 : samples.size();
            long first = count == 0 ? -1 : samples.get(0).timeUs();
            long last = count == 0 ? -1 : samples.get(count - 1).timeUs();
            int unrecorded = 0;
            if (samples != null) {
                for (Sample s : samples) {
                    if (!s.hasValue()) {
                        unrecorded++;
                    }
                }
            }
            topics.add(new Topic(
                    id,
                    d != null ? d.getName() : "topic-" + id,
                    d != null ? d.getJavaType() : "unknown",
                    d != null ? d.getValueType() : EngramProto.ValueType.VALUE_TYPE_UNSPECIFIED,
                    count, first, last, unrecorded, d != null));
        }

        return new RecordedFile(header, events, topics, series, init, start, stop, truncated);
    }

    private static Object decode(EngramProto.TopicValue value) {
        if (value == null) {
            return UNRECORDED;
        }
        switch (value.getValCase()) {
            case DOUBLE_VAL:
                return value.getDoubleVal();
            case FLOAT_VAL:
                return value.getFloatVal();
            case INT32_VAL:
                return value.getInt32Val();
            case INT64_VAL:
                return value.getInt64Val();
            case BOOL_VAL:
                return value.getBoolVal();
            case STRING_VAL:
                return value.getStringVal();
            case BYTES_VAL:
                return value.getBytesVal().toByteArray();
            default:
                return UNRECORDED;
        }
    }

    String opModeName() {
        return header.getOpmodeName();
    }

    int formatVersion() {
        return header.getFormatVersion();
    }

    List<Topic> topics() {
        return topics;
    }

    Optional<Topic> topic(String name) {
        return Optional.ofNullable(byName.get(name));
    }

    long initTimeUs() {
        return initTimeUs;
    }

    long startTimeUs() {
        return startTimeUs;
    }

    long stopTimeUs() {
        return stopTimeUs;
    }

    boolean isTruncated() {
        return truncated;
    }

    int eventCount() {
        return events.size();
    }

    long durationUs() {
        long end = stopTimeUs;
        if (end < 0) {
            end = events.isEmpty() ? -1 : events.get(events.size() - 1).getRelTimeUs();
        }
        long begin = startTimeUs >= 0 ? startTimeUs : initTimeUs;
        return (end < 0 || begin < 0) ? -1 : end - begin;
    }

    Capture captureReport() {
        boolean complete = !truncated && stopTimeUs >= 0 && initTimeUs >= 0 && !topics.isEmpty();
        if (complete) {
            for (Topic t : topics) {
                if (!t.isDeclared() || t.publishCount() == 0) {
                    complete = false;
                    break;
                }
            }
        }
        return new Capture(complete);
    }

    List<Sample> samples(String topicName) {
        return samples(requireTopic(topicName).id(), 0, Long.MAX_VALUE);
    }

    List<Sample> samples(String topicName, long fromUs, long toUs) {
        return samples(requireTopic(topicName).id(), fromUs, toUs);
    }

    List<Sample> samples(int topicId, long fromUs, long toUs) {
        List<Sample> series = seriesById.get(topicId);
        if (series == null) {
            return new ArrayList<>();
        }
        List<Sample> out = new ArrayList<>();
        for (Sample s : series) {
            if (s.timeUs() >= fromUs && s.timeUs() <= toUs) {
                out.add(s);
            }
        }
        return out;
    }

    Optional<Object> valueAt(String topicName, long timeUs) {
        Topic topic = requireTopic(topicName);
        List<Sample> series = seriesById.get(topic.id());
        if (series == null || series.isEmpty()) {
            return Optional.empty();
        }
        Object latest = null;
        boolean found = false;
        for (Sample s : series) {
            if (s.timeUs() > timeUs) {
                break;
            }
            latest = s.value();
            found = true;
        }
        return found ? Optional.of(latest) : Optional.empty();
    }

    Stats stats(String topicName) {
        return stats(requireTopic(topicName).id(), 0, Long.MAX_VALUE);
    }

    Stats stats(int topicId, long fromUs, long toUs) {
        List<Sample> inRange = samples(topicId, fromUs, toUs);
        int numeric = 0;
        int unrecorded = 0;
        double min = Double.POSITIVE_INFINITY;
        double max = Double.NEGATIVE_INFINITY;
        double sum = 0;
        for (Sample s : inRange) {
            if (!s.hasValue()) {
                unrecorded++;
                continue;
            }
            if (s.value() instanceof Number) {
                double d = ((Number) s.value()).doubleValue();
                numeric++;
                sum += d;
                if (d < min) {
                    min = d;
                }
                if (d > max) {
                    max = d;
                }
            }
        }
        return new Stats(inRange.size(), numeric, unrecorded,
                numeric == 0 ? Double.NaN : min,
                numeric == 0 ? Double.NaN : max,
                sum);
    }

    private Topic requireTopic(String name) {
        Topic topic = byName.get(name);
        if (topic == null) {
            throw new IllegalArgumentException("no such topic in this recording: '" + name + "'");
        }
        return topic;
    }
}
