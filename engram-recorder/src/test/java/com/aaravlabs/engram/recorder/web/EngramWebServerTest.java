package com.aaravlabs.engram.recorder.web;

import com.aaravlabs.engram.recorder.EngramSession;
import com.aaravlabs.engram.recorder.Recorder;
import com.aaravlabs.engram.recorder.RecorderConfig;
import com.aaravlabs.synapse.Orchestrator;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.zip.GZIPOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

class EngramWebServerTest {

    private final List<EngramWebServer> servers = new ArrayList<>();

    @AfterEach
    void stopServers() {
        for (EngramWebServer server : servers) {
            server.stop();
        }
        servers.clear();
        EngramWebServer.stopShared();
    }

    private EngramWebServer startServer(File dir) throws IOException {
        EngramWebServer server = new EngramWebServer(dir, 0, "127.0.0.1");
        server.start();
        servers.add(server);
        return server;
    }

    /** Writes one recording with the web server explicitly opted out. */
    private File writeRecording(File dir, String name, String opMode, Object... publishes)
            throws IOException {
        Orchestrator orchestrator = Orchestrator.create(opMode);
        try {
            RecorderConfig config = RecorderConfig.builder().withWebServerPort(0).build();
            EngramSession session = EngramSession.start(opMode, new File(dir, name), orchestrator, config, null);
            try {
                session.markStart();
                for (int i = 0; i < publishes.length; i += 2) {
                    session.orchestrator().publish((String) publishes[i], publishes[i + 1]);
                }
            } finally {
                session.close();
            }
        } finally {
            orchestrator.close();
        }
        return new File(dir, name);
    }

    private static final class HttpResult {
        final int code;
        final String body;

        HttpResult(int code, String body) {
            this.code = code;
            this.body = body;
        }
    }

    private HttpResult httpGet(int port, String path) throws IOException {
        HttpURLConnection conn = (HttpURLConnection) new URL("http://127.0.0.1:" + port + path).openConnection();
        conn.setConnectTimeout(5000);
        conn.setReadTimeout(5000);
        conn.setRequestProperty("Connection", "close");
        int code = conn.getResponseCode();
        InputStream in = code >= 400 ? conn.getErrorStream() : conn.getInputStream();
        String body = in == null ? "" : new String(readAll(in), StandardCharsets.UTF_8);
        conn.disconnect();
        return new HttpResult(code, body);
    }

    private static byte[] readAll(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        try (InputStream stream = in) {
            while ((n = stream.read(buf)) >= 0) {
                out.write(buf, 0, n);
            }
        }
        return out.toByteArray();
    }

    private static int countOccurrences(String haystack, String needle) {
        int count = 0;
        int idx = 0;
        while ((idx = haystack.indexOf(needle, idx)) >= 0) {
            count++;
            idx += needle.length();
        }
        return count;
    }

    @Test
    void servesIndexAndListsRecordingsNewestFirst(@TempDir File dir) throws IOException {
        File older = writeRecording(dir, "older.engram", "Older", "drive/power", 0.5);
        File newer = writeRecording(dir, "newer.engram", "Newer", "drive/power", 0.75);
        assertTrue(older.setLastModified(1_000_000L));
        assertTrue(newer.setLastModified(2_000_000L));

        EngramWebServer server = startServer(dir);

        HttpResult index = httpGet(server.port(), "/");
        assertEquals(200, index.code);
        assertTrue(index.body.contains("Engram"), index.body.substring(0, Math.min(200, index.body.length())));
        assertTrue(index.body.contains("/api/live"), "robot UI should ship the live client");

        HttpResult recordings = httpGet(server.port(), "/api/recordings");
        assertEquals(200, recordings.code);
        assertTrue(recordings.body.contains("\"id\":\"newer.engram\""), recordings.body);
        assertTrue(recordings.body.contains("\"opMode\":\"Older\""), recordings.body);
        assertTrue(recordings.body.indexOf("newer.engram") < recordings.body.indexOf("older.engram"),
                "newest first: " + recordings.body);
    }

    @Test
    void stateSeriesAndExportDescribeARecording(@TempDir File dir) throws IOException {
        writeRecording(dir, "run.engram", "MyTeleOp",
                "drive/power", 0.25, "drive/power", 0.5, "drive/power", -0.75,
                "g1/a", true, "g1/a", false,
                "nav/label", "go");

        EngramWebServer server = startServer(dir);

        HttpResult state = httpGet(server.port(), "/api/state?rec=run.engram");
        assertEquals(200, state.code);
        assertTrue(state.body.contains("\"opMode\":\"MyTeleOp\""), state.body);
        assertTrue(state.body.contains("\"complete\":true"), state.body);
        assertTrue(state.body.contains("\"name\":\"drive/power\""), state.body);
        assertTrue(state.body.contains("\"kind\":\"numeric\""), state.body);
        assertTrue(state.body.contains("\"name\":\"g1/a\""), state.body);
        assertTrue(state.body.contains("\"kind\":\"bool\""), state.body);
        assertTrue(state.body.contains("\"name\":\"nav/label\""), state.body);
        assertTrue(state.body.contains("\"kind\":\"text\""), state.body);
        assertTrue(state.body.contains("\"go\""), state.body);

        HttpResult series = httpGet(server.port(),
                "/api/series?rec=run.engram&topic=drive/power&max=2000");
        assertEquals(200, series.code);
        assertEquals(3, countOccurrences(series.body, "\"v\":"), series.body);
        assertTrue(series.body.contains("\"v\":0.25"), series.body);
        assertTrue(series.body.contains("\"v\":-0.75"), series.body);
        assertTrue(series.body.contains("\"downsampledFrom\":3"), series.body);

        HttpResult csv = httpGet(server.port(),
                "/api/export?rec=run.engram&topic=drive/power&format=csv");
        assertEquals(200, csv.code);
        assertTrue(csv.body.startsWith("time_us,value"), csv.body);
        assertTrue(csv.body.contains("0.25") && csv.body.contains("-0.75"), csv.body);
    }

    @Test
    void seriesDownsamplesToTheRequestedMaximum(@TempDir File dir) throws IOException {
        Orchestrator orchestrator = Orchestrator.create("Many");
        try {
            RecorderConfig config = RecorderConfig.builder().withWebServerPort(0).build();
            EngramSession session = EngramSession.start("Many", new File(dir, "many.engram"),
                    orchestrator, config, null);
            try {
                session.markStart();
                for (int i = 0; i < 100; i++) {
                    session.orchestrator().publish("ramp", (double) i);
                }
            } finally {
                session.close();
            }
        } finally {
            orchestrator.close();
        }

        EngramWebServer server = startServer(dir);
        HttpResult series = httpGet(server.port(), "/api/series?rec=many.engram&topic=ramp&max=4");
        assertEquals(200, series.code);
        assertTrue(countOccurrences(series.body, "\"t\":") <= 4, series.body);
        assertTrue(series.body.contains("\"downsampledFrom\":100"), series.body);
    }

    @Test
    void unknownAndTraversalRecordingsAreRejected(@TempDir File dir) throws IOException {
        writeRecording(dir, "run.engram", "Op", "drive/power", 0.5);
        EngramWebServer server = startServer(dir);

        assertEquals(400, httpGet(server.port(), "/api/state?rec=nope.engram").code);
        assertEquals(400, httpGet(server.port(), "/api/state?rec=..%2Fsecret.engram").code);
        assertEquals(400, httpGet(server.port(), "/api/series?rec=run.engram&topic=nope").code);
        assertEquals(404, httpGet(server.port(), "/api/bogus").code);
    }

    @Test
    void gzippedRecordingsAreListedAndParsed(@TempDir File dir) throws IOException {
        File plain = writeRecording(dir, "run.engram", "Zipped", "drive/power", 0.125);
        File gz = new File(dir, "run.engram.gz");
        try (InputStream in = new FileInputStream(plain);
             OutputStream out = new GZIPOutputStream(new FileOutputStream(gz))) {
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) >= 0) {
                out.write(buf, 0, n);
            }
        }

        EngramWebServer server = startServer(dir);
        HttpResult state = httpGet(server.port(), "/api/state?rec=run.engram.gz");
        assertEquals(200, state.code);
        assertTrue(state.body.contains("\"kind\":\"numeric\""), state.body);
    }

    @Test
    void liveStreamReplaysHistoryThenTailsNewPublishes(@TempDir File dir) throws Exception {
        File file = new File(dir, "live.engram");
        RecorderConfig config = RecorderConfig.builder()
                .withFlushIntervalMs(10)
                .withMaxEventsPerFlush(1)
                .build();
        Recorder recorder = Recorder.open(file, "LiveOp", config);
        recorder.recordStart();
        recorder.onPublish("drive/power", 1.5, 0L);
        recorder.flush();

        EngramWebServer server = startServer(dir);
        server.setLiveFile(file);

        StringBuilder seen = new StringBuilder();
        try (Socket socket = new Socket("127.0.0.1", server.port())) {
            socket.setSoTimeout(5000);
            OutputStream out = socket.getOutputStream();
            out.write(("GET /api/live?rec=live.engram HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n")
                    .getBytes(StandardCharsets.UTF_8));
            out.flush();
            BufferedReader reader = new BufferedReader(
                    new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));

            readUntil(reader, seen, "\"v\":1.5");

            recorder.onPublish("drive/power", 2.5, 0L);
            recorder.flush();
            readUntil(reader, seen, "\"v\":2.5");
        } finally {
            recorder.close();
        }
        String all = seen.toString();
        assertTrue(all.contains("\"topic\":\"drive/power\""), all);
        assertTrue(all.contains("\"type\":\"lifecycle\""), all);
    }

    @Test
    void manyParallelSeriesRequestsAllSucceed(@TempDir File dir) throws Exception {
        File file = new File(dir, "busy.engram");
        Recorder recorder = Recorder.open(file, "Busy", RecorderConfig.defaults());
        try {
            recorder.recordStart();
            for (int i = 0; i < 4000; i++) {
                recorder.onPublish("topic/" + (i % 8), (double) i, 0L);
            }
            recorder.flush();
        } finally {
            recorder.close();
        }

        EngramWebServer server = startServer(dir);
        ExecutorService pool = Executors.newFixedThreadPool(16);
        try {
            List<Future<HttpResult>> futures = new ArrayList<>();
            for (int i = 0; i < 32; i++) {
                final int topic = i % 8;
                futures.add(pool.submit(() -> httpGet(server.port(),
                        "/api/series?rec=busy.engram&topic=topic/" + topic + "&max=50")));
            }
            for (Future<HttpResult> f : futures) {
                assertEquals(200, f.get().code);
            }
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void liveFileSnapshotIsServedWithinTtlInsteadOfReparsing(@TempDir File dir) throws Exception {
        File file = new File(dir, "growing.engram");
        RecorderConfig config = RecorderConfig.builder()
                .withFlushIntervalMs(10)
                .withMaxEventsPerFlush(1)
                .build();
        Recorder recorder = Recorder.open(file, "Growing", config);
        long savedTtl = EngramWebServer.liveCacheTtlMs;
        EngramWebServer.liveCacheTtlMs = 60_000L;
        try {
            recorder.onPublish("drive/power", 1.0, 0L);
            recorder.flush();

            EngramWebServer server = startServer(dir);
            server.setLiveFile(file);

            HttpResult first = httpGet(server.port(),
                    "/api/series?rec=growing.engram&topic=drive/power");
            assertEquals(200, first.code);
            assertTrue(first.body.contains("\"downsampledFrom\":1"), first.body);

            recorder.onPublish("drive/power", 2.0, 0L);
            recorder.flush();

            // Within the TTL the cached snapshot is served even though the
            // file grew -- reparsing per request is what saturated the RC.
            HttpResult second = httpGet(server.port(),
                    "/api/series?rec=growing.engram&topic=drive/power");
            assertEquals(200, second.code);
            assertTrue(second.body.contains("\"downsampledFrom\":1"), second.body);
        } finally {
            EngramWebServer.liveCacheTtlMs = savedTtl;
            recorder.close();
        }
    }

    @Test
    void liveStreamAfterUsSkipsAlreadyPlottedEvents(@TempDir File dir) throws Exception {
        File file = new File(dir, "after.engram");
        Recorder recorder = Recorder.open(file, "After",
                RecorderConfig.builder().withFlushIntervalMs(10).withMaxEventsPerFlush(1).build());
        recorder.onPublish("drive/power", 1.5, 0L);
        recorder.flush();

        EngramWebServer server = startServer(dir);
        server.setLiveFile(file);

        // Read back the first sample's actual rel_time_us rather than
        // assuming one: the recorder's clock starts inside Recorder.open,
        // whose duration varies (this test flaked on CI when it crossed
        // the assumed 1500us boundary).
        HttpResult series = httpGet(server.port(), "/api/series?rec=after.engram&topic=drive/power");
        assertEquals(200, series.code);
        int tPos = series.body.indexOf("\"t\":");
        assertTrue(tPos >= 0, series.body);
        int tEnd = tPos + 4;
        while (tEnd < series.body.length() && Character.isDigit(series.body.charAt(tEnd))) {
            tEnd++;
        }
        long firstUs = Long.parseLong(series.body.substring(tPos + 4, tEnd));

        StringBuilder seen = new StringBuilder();
        try (Socket socket = new Socket("127.0.0.1", server.port())) {
            socket.setSoTimeout(5000);
            OutputStream out = socket.getOutputStream();
            out.write(("GET /api/live?rec=after.engram&afterUs=" + firstUs + " HTTP/1.1\r\nHost: 127.0.0.1\r\n\r\n")
                    .getBytes(StandardCharsets.UTF_8));
            out.flush();
            BufferedReader reader = new BufferedReader(
                    new InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8));

            recorder.onPublish("drive/power", 2.5, 0L);
            recorder.flush();

            readUntil(reader, seen, "\"v\":2.5");
        } finally {
            recorder.close();
        }
        assertFalse(seen.toString().contains("\"v\":1.5"),
                "events at or before afterUs must not be replayed: " + seen);
        assertTrue(seen.toString().contains("\"topic\":\"drive/power\""), seen.toString());
    }

    private static void readUntil(BufferedReader reader, StringBuilder seen, String needle)
            throws IOException {
        long deadline = System.nanoTime() + 5_000_000_000L;
        while (System.nanoTime() < deadline) {
            String line = reader.readLine();
            if (line == null) {
                break;
            }
            seen.append(line).append('\n');
            if (seen.indexOf(needle) >= 0) {
                return;
            }
        }
        fail("timed out waiting for " + needle + " in live stream; saw: " + seen);
    }

    @Test
    void webServerIsOnByDefaultAndOptOutDisablesIt() {
        // 36472: "ENGRA" on a phone keypad, and not the squatted-on 8080.
        assertEquals(36472, RecorderConfig.DEFAULT_WEB_SERVER_PORT);
        assertEquals(36472, EngramWebServer.DEFAULT_PORT);
        assertEquals(RecorderConfig.DEFAULT_WEB_SERVER_PORT, RecorderConfig.defaults().webServerPort());
        assertTrue(RecorderConfig.defaults().isWebServerEnabled());

        RecorderConfig disabled = RecorderConfig.builder().withWebServerEnabled(false).build();
        assertEquals(0, disabled.webServerPort());
        assertFalse(disabled.isWebServerEnabled());

        assertEquals(0, RecorderConfig.builder().withWebServerPort(0).build().webServerPort());
        assertEquals(RecorderConfig.DEFAULT_WEB_SERVER_PORT,
                RecorderConfig.builder().withWebServerEnabled(false).withWebServerEnabled(true)
                        .build().webServerPort());
        assertEquals(9090, RecorderConfig.builder().withWebServerPort(9090)
                .withWebServerEnabled(true).build().webServerPort());
    }

    @Test
    void sessionStartsSharedServerAndOptedOutSessionHasNone(@TempDir File dir) throws Exception {
        int port;
        try (ServerSocket probe = new ServerSocket(0)) {
            port = probe.getLocalPort();
        }

        Orchestrator orchestrator = Orchestrator.create("Webby");
        EngramSession session;
        try {
            RecorderConfig enabled = RecorderConfig.builder().withWebServerPort(port).build();
            session = EngramSession.start("Webby", new File(dir, "webby.engram"),
                    orchestrator, enabled, null);
            session.orchestrator().publish("drive/power", 0.5);
            assertNotNull(session.webServer());
            assertTrue(session.webServer().isRunning());
            assertEquals(port, session.webServer().port());
            assertEquals(fileCanonical(session.webServer().liveFile()), new File(dir, "webby.engram").getCanonicalFile());

            HttpResult recordings = httpGet(port, "/api/recordings");
            assertEquals(200, recordings.code);
            assertTrue(recordings.body.contains("\"live\":true"), recordings.body);

            session.close();
            // Process-lifetime: closing the OpMode unregisters the live file
            // but leaves the server listening for finished runs.
            assertTrue(session.webServer().isRunning());
            assertNull(session.webServer().liveFile());
        } finally {
            orchestrator.close();
        }

        Orchestrator second = Orchestrator.create("Quiet");
        try {
            RecorderConfig disabled = RecorderConfig.builder().withWebServerEnabled(false).build();
            EngramSession quiet = EngramSession.start("Quiet", new File(dir, "quiet.engram"),
                    second, disabled, null);
            try {
                assertNull(quiet.webServer());
            } finally {
                quiet.close();
            }
        } finally {
            second.close();
        }
    }

    private static File fileCanonical(File f) throws IOException {
        return f == null ? null : f.getCanonicalFile();
    }
}
