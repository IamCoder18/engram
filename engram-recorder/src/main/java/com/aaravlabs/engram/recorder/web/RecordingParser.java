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
import java.util.HashMap;
import java.util.Map;
import java.util.zip.GZIPInputStream;

/**
 * Small shared helpers for the web server's file access: reading just the
 * header message (for directory listings) and tailing a file still being
 * written (for live streaming). Bulk reading lives in {@link RecordingIndex},
 * which streams and retains no per-event objects.
 */
final class RecordingParser {

    /** Header fields, readable from the first framed message alone. */
    static final class Header {
        String opMode = "";
        int formatVersion;
        long startEpochMs;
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
