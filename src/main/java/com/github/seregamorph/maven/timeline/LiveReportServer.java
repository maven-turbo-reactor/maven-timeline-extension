package com.github.seregamorph.maven.timeline;

import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.math.BigDecimal;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.annotation.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Progressive (live) report, enabled with {@code -DtimelineLive=true}: an embedded HTTP server bound to the loopback
 * interface serves the live page ({@code build-report.html}), the fixed {@code timeline-metadata.json} and the
 * {@code timeline-events.jsonl} log which grows during the build. Everything is served from memory. The server is
 * stopped when the build is over ({@link #finish}); the page then shows the path of the final report.
 *
 * @author Sergey Chernov
 */
public class LiveReportServer {

    private static final Logger LOGGER = LoggerFactory.getLogger(LiveReportServer.class);

    static final String REPORT_PATH = "/build-report.html";
    static final String METADATA_PATH = "/timeline-metadata.json";
    static final String EVENTS_PATH = "/timeline-events.jsonl";

    private static final Pattern RANGE = Pattern.compile("bytes=(\\d+)-");
    // the server is reachable only via the loopback interface; the Host check also defeats DNS rebinding
    private static final Pattern ALLOWED_HOST = Pattern.compile("(localhost|127\\.0\\.0\\.1|\\[::1])(:\\d+)?");

    // the page polls every second: wait a bit longer than that for its last poll when the build is over
    private static final long FINISH_DRAIN_TIMEOUT_MS = 3000L;
    // a page which has not polled for that long is considered gone (not waited for)
    private static final long ACTIVE_POLLER_MS = 5000L;

    private final byte[] liveHtml;
    private final byte[] metadata;

    // @GuardedBy("this")
    private final ByteArrayOutputStream events = new ByteArrayOutputStream();
    // @GuardedBy("this") size of the event log already sent by an events response
    private long eventsServedBytes;
    // @GuardedBy("this") time of the latest events request, 0 if none
    private long lastEventsPollMs;

    @Nullable
    private HttpServer server;
    @Nullable
    private ExecutorService executor;

    LiveReportServer(byte[] liveHtml, long startEpochMs, @Nullable String builder, @Nullable String reportPath) {
        this.liveHtml = liveHtml;
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("version", 1);
        meta.put("buildId", UUID.randomUUID().toString());
        meta.put("startEpochMs", startEpochMs);
        meta.put("builder", builder);
        meta.put("report", reportPath);
        this.metadata = JsonSerializers.serialize(meta);
    }

    /**
     * Starts the server on the loopback interface.
     *
     * @param port the port, 0 for an ephemeral one
     */
    synchronized void start(int port) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), port), 0);
        AtomicInteger counter = new AtomicInteger();
        ExecutorService executor = Executors.newFixedThreadPool(2, r -> {
            Thread thread = new Thread(r, "timeline-live-http-" + counter.incrementAndGet());
            thread.setDaemon(true);
            return thread;
        });
        server.setExecutor(executor);
        server.createContext("/", this::handle);
        server.start();
        this.server = server;
        this.executor = executor;
    }

    synchronized int getPort() {
        if (server == null) {
            throw new IllegalStateException("Not started");
        }
        return server.getAddress().getPort();
    }

    String getUrl() {
        return "http://localhost:" + getPort() + "/";
    }

    /**
     * Appends an event line {@code {"e": type, ...fields}}.
     */
    void emit(String type, Map<String, ?> fields) {
        ObjectNode node = JsonSerializers.createObjectNode();
        node.put("e", type);
        node.setAll(JsonSerializers.toObjectNode(fields));
        append(node);
    }

    /**
     * Appends an event line {@code {"e": type, ...fields, ...properties of pojo}}.
     */
    void emit(String type, Map<String, ?> fields, Object pojo) {
        ObjectNode node = JsonSerializers.createObjectNode();
        node.put("e", type);
        node.setAll(JsonSerializers.toObjectNode(fields));
        node.setAll(JsonSerializers.toObjectNode(pojo));
        append(node);
    }

    private void append(ObjectNode node) {
        byte[] line = (JsonSerializers.toCompactString(node) + "\n").getBytes(StandardCharsets.UTF_8);
        synchronized (this) {
            events.write(line, 0, line.length);
        }
    }

    /**
     * Appends the {@code end} event (unless the build data could not be completed) and stops the server.
     */
    void finish(@Nullable BigDecimal t) {
        if (t != null) {
            Map<String, Object> fields = new LinkedHashMap<>();
            fields.put("t", t);
            emit("end", fields);
        }
        awaitDrained(FINISH_DRAIN_TIMEOUT_MS);
        stop();
    }

    /**
     * Gives a polling page the chance to fetch the tail of the event log (the last goals and the {@code end} event)
     * before the server is stopped, otherwise the page would freeze on a stale state. Returns immediately if no page
     * is polling (none ever did or the last poll is too old, e.g. the tab was closed).
     */
    synchronized void awaitDrained(long timeoutMs) {
        long deadline = System.currentTimeMillis() + timeoutMs;
        while (server != null && eventsServedBytes < events.size()
            && lastEventsPollMs != 0L && System.currentTimeMillis() - lastEventsPollMs < ACTIVE_POLLER_MS) {
            long remaining = deadline - System.currentTimeMillis();
            if (remaining <= 0L) {
                return;
            }
            try {
                wait(remaining);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    /**
     * Stops the server (idempotent). It must always be called: the dispatcher thread of the JDK server is not
     * a daemon one.
     */
    synchronized void stop() {
        if (server != null) {
            server.stop(0);
            server = null;
        }
        if (executor != null) {
            executor.shutdownNow();
            executor = null;
        }
    }

    private void handle(HttpExchange exchange) throws IOException {
        try {
            String method = exchange.getRequestMethod();
            String host = exchange.getRequestHeaders().getFirst("Host");
            String path = exchange.getRequestURI().getPath();
            exchange.getResponseHeaders().set("Cache-Control", "no-store");
            if (host == null || !ALLOWED_HOST.matcher(host.toLowerCase(Locale.ROOT)).matches()) {
                send(exchange, 403, "text/plain; charset=utf-8", bytes("Forbidden"));
            } else if (!"GET".equals(method) && !"HEAD".equals(method)) {
                exchange.getResponseHeaders().set("Allow", "GET, HEAD");
                send(exchange, 405, "text/plain; charset=utf-8", bytes("Method Not Allowed"));
            } else if ("/".equals(path) || REPORT_PATH.equals(path)) {
                send(exchange, 200, "text/html; charset=utf-8", liveHtml);
            } else if (METADATA_PATH.equals(path)) {
                send(exchange, 200, "application/json; charset=utf-8", metadata);
            } else if (EVENTS_PATH.equals(path)) {
                sendEvents(exchange);
            } else {
                send(exchange, 404, "text/plain; charset=utf-8", bytes("Not Found"));
            }
        } catch (IOException | RuntimeException e) {
            LOGGER.debug("Failed to serve {}: {}", exchange.getRequestURI(), e.toString());
        } finally {
            exchange.close();
        }
    }

    /**
     * Serves the event log, honouring {@code Range: bytes=N-} so the page fetches only the appended part.
     */
    private void sendEvents(HttpExchange exchange) throws IOException {
        byte[] all;
        synchronized (this) {
            all = events.toByteArray();
            lastEventsPollMs = System.currentTimeMillis();
        }
        String contentType = "application/x-ndjson; charset=utf-8";
        exchange.getResponseHeaders().set("Accept-Ranges", "bytes");
        String range = exchange.getRequestHeaders().getFirst("Range");
        Matcher matcher = range == null ? null : RANGE.matcher(range.trim());
        if (matcher != null && matcher.matches()) {
            long from;
            try {
                from = Long.parseLong(matcher.group(1));
            } catch (NumberFormatException e) {
                from = Long.MAX_VALUE;
            }
            if (from >= all.length) {
                exchange.getResponseHeaders().set("Content-Range", "bytes */" + all.length);
                send(exchange, 416, contentType, new byte[0]);
            } else {
                exchange.getResponseHeaders().set("Content-Range",
                    "bytes " + from + "-" + (all.length - 1) + "/" + all.length);
                send(exchange, 206, contentType, Arrays.copyOfRange(all, (int) from, all.length));
            }
        } else {
            send(exchange, 200, contentType, all);
        }
        // only once the response is written: finish() stops the server as soon as the log is drained, which would
        // abort a response still in flight
        synchronized (this) {
            eventsServedBytes = Math.max(eventsServedBytes, all.length);
            notifyAll();
        }
    }

    private static void send(HttpExchange exchange, int status, String contentType, byte[] body) throws IOException {
        exchange.getResponseHeaders().set("Content-Type", contentType);
        boolean head = "HEAD".equals(exchange.getRequestMethod());
        if (head || body.length == 0) {
            // -1: no response body
            exchange.sendResponseHeaders(status, -1);
        } else {
            exchange.sendResponseHeaders(status, body.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(body);
            }
        }
    }

    private static byte[] bytes(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }
}
