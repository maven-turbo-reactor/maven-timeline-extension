package com.github.seregamorph.maven.timeline;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.json.JsonMapper;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.math.BigDecimal;
import java.net.HttpURLConnection;
import java.net.Socket;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class LiveReportServerTest {

    private static final JsonMapper MAPPER = new JsonMapper();

    private LiveReportServer server;

    @BeforeEach
    void setUp() throws IOException {
        server = new LiveReportServer(bytes("live page"), 1000L, "multithreaded", "/tmp/build-report.html");
        server.start(0);
    }

    @AfterEach
    void tearDown() {
        server.stop();
    }

    @Test
    public void shouldServePageAndMetadata() throws IOException {
        assertTrue(server.getUrl().startsWith("http://localhost:"));
        Response root = get("/", null);
        assertEquals(200, root.status);
        assertEquals("live page", root.body);
        assertTrue(root.contentType.startsWith("text/html"));
        assertEquals("live page", get(LiveReportServer.REPORT_PATH, null).body);

        Response meta = get(LiveReportServer.METADATA_PATH, null);
        assertEquals(200, meta.status);
        JsonNode node = MAPPER.readTree(meta.body);
        assertEquals(1, node.get("version").asInt());
        assertEquals(1000L, node.get("startEpochMs").asLong());
        assertEquals("multithreaded", node.get("builder").asText());
        assertEquals("/tmp/build-report.html", node.get("report").asText());
        assertFalse(node.get("buildId").asText().isEmpty());
    }

    @Test
    public void shouldServeEventsWithRanges() throws IOException {
        Response empty = get(LiveReportServer.EVENTS_PATH, null);
        assertEquals(200, empty.status);
        assertEquals("", empty.body);

        Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("modules", 3);
        server.emit("session", fields);
        String first = "{\"e\":\"session\",\"modules\":3}\n";
        assertEquals(first, get(LiveReportServer.EVENTS_PATH, null).body);

        Response nothingNew = get(LiveReportServer.EVENTS_PATH, "bytes=" + first.length() + "-");
        assertEquals(416, nothingNew.status);

        server.emit("metric", Collections.singletonMap("t", new BigDecimal("1.5")));
        Response tail = get(LiveReportServer.EVENTS_PATH, "bytes=" + first.length() + "-");
        assertEquals(206, tail.status);
        String second = "{\"e\":\"metric\",\"t\":1.5}\n";
        assertEquals(second, tail.body);
        int total = first.length() + second.length();
        assertEquals("bytes " + first.length() + "-" + (total - 1) + "/" + total, tail.contentRange);
    }

    @Test
    public void shouldRejectUnknownPathsAndForeignHosts() throws IOException {
        assertEquals(404, get("/other.json", null).status);
        assertEquals(405, rawStatus("POST", "localhost:" + server.getPort()));
        assertEquals(403, rawStatus("GET", "evil.example.com"));
        assertEquals(200, rawStatus("GET", "127.0.0.1:" + server.getPort()));
    }

    @Test
    public void shouldStopOnFinish() throws IOException {
        int port = server.getPort();
        server.finish(new BigDecimal("2.5"));
        // idempotent
        server.stop();
        assertThrows(IOException.class, () -> new Socket("127.0.0.1", port).close());
    }

    @Test
    public void shouldNotWaitOnFinishWithoutPoller() {
        server.emit("session", Collections.singletonMap("modules", 1));
        long start = System.currentTimeMillis();
        server.finish(new BigDecimal("2.5"));
        assertTrue(System.currentTimeMillis() - start < 1000L);
    }

    @Test
    public void shouldServeTailBeforeStoppingOnFinish() throws Exception {
        server.emit("session", Collections.singletonMap("modules", 1));
        String first = get(LiveReportServer.EVENTS_PATH, null).body;
        // the last goal completes and the build ends between two polls of the page
        server.emit("goal", Collections.singletonMap("name", "last"));
        Thread finisher = new Thread(() -> server.finish(new BigDecimal("2.5")));
        finisher.start();
        Thread.sleep(200L);
        assertTrue(finisher.isAlive());

        Response tail = get(LiveReportServer.EVENTS_PATH, "bytes=" + first.length() + "-");
        assertEquals(206, tail.status);
        assertEquals("{\"e\":\"goal\",\"name\":\"last\"}\n{\"e\":\"end\",\"t\":2.5}\n", tail.body);
        finisher.join(2000L);
        assertFalse(finisher.isAlive());
    }

    // HttpURLConnection does not allow to override the Host header
    private int rawStatus(String method, String host) throws IOException {
        try (Socket socket = new Socket("127.0.0.1", server.getPort())) {
            socket.getOutputStream().write((method + " " + LiveReportServer.METADATA_PATH + " HTTP/1.1\r\n"
                + "Host: " + host + "\r\nContent-Length: 0\r\nConnection: close\r\n\r\n")
                .getBytes(StandardCharsets.US_ASCII));
            String statusLine = read(socket.getInputStream()).split("\r\n", 2)[0];
            return Integer.parseInt(statusLine.split(" ")[1]);
        }
    }

    private Response get(String path, String range) throws IOException {
        HttpURLConnection connection = (HttpURLConnection) new URL(
            "http://127.0.0.1:" + server.getPort() + path).openConnection();
        if (range != null) {
            connection.setRequestProperty("Range", range);
        }
        try {
            int status = connection.getResponseCode();
            InputStream in = status < 400 ? connection.getInputStream() : connection.getErrorStream();
            String body = in == null ? "" : read(in);
            return new Response(status, body, connection.getContentType(),
                connection.getHeaderField("Content-Range"));
        } finally {
            connection.disconnect();
        }
    }

    private static String read(InputStream in) throws IOException {
        try (InputStream input = in) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[4096];
            int n;
            while ((n = input.read(buffer)) != -1) {
                out.write(buffer, 0, n);
            }
            return new String(out.toByteArray(), StandardCharsets.UTF_8);
        }
    }

    private static byte[] bytes(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    private static final class Response {
        final int status;
        final String body;
        final String contentType;
        final String contentRange;

        Response(int status, String body, String contentType, String contentRange) {
            this.status = status;
            this.body = body;
            this.contentType = contentType;
            this.contentRange = contentRange;
        }
    }
}
