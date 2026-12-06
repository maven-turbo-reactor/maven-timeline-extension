package com.github.seregamorph.maven.timeline;

import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import javax.annotation.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Writer of the progressive (live) report, enabled with {@code -DtimelineLive=true}: the page
 * ({@code build-report.html}) is written at the build start and polls (over HTTP) the fixed
 * {@code timeline-metadata.json} and the {@code timeline-events.jsonl} log appended during the build. When the build
 * is over, the page is replaced with the regular self-contained report.
 *
 * <p>Events are serialized on the calling (Maven) thread and appended to the file by a daemon thread. Every written
 * line is kept in memory, so if the file disappears or is altered (e.g. deleted by a clean), all the live files are
 * recreated.
 *
 * @author Sergey Chernov
 */
public class LiveReportWriter {

    private static final Logger LOGGER = LoggerFactory.getLogger(LiveReportWriter.class);

    static final String METADATA_FILE = "timeline-metadata.json";
    static final String EVENTS_FILE = "timeline-events.jsonl";
    static final String REPORT_FILE = "build-report.html";

    private static final long FLUSH_INTERVAL_MS = 250L;

    private final File dir;
    private final byte[] liveHtml;
    private final byte[] metadata;

    private final ConcurrentLinkedQueue<String> pending = new ConcurrentLinkedQueue<>();
    private final Thread worker;

    // @GuardedBy("this")
    private final List<byte[]> lines = new ArrayList<>();
    // @GuardedBy("this")
    private long writtenBytes = -1L;
    // @GuardedBy("this")
    private boolean finished;
    // @GuardedBy("this")
    private boolean warned;

    private volatile boolean active = true;

    LiveReportWriter(File dir, byte[] liveHtml, long startEpochMs, @Nullable String builder) {
        this.dir = dir;
        this.liveHtml = liveHtml;
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("version", 1);
        meta.put("buildId", UUID.randomUUID().toString());
        meta.put("startEpochMs", startEpochMs);
        meta.put("builder", builder);
        this.metadata = JsonSerializers.serialize(meta);
        this.worker = new Thread(this::run, "timeline-live");
        this.worker.setDaemon(true);
    }

    /**
     * The live report goes to a directory inside the sources ({@code .mvn/target}), keep it out of VCS.
     */
    static void ensureGitIgnore(File dir) {
        File gitIgnore = new File(dir, ".gitignore");
        if (!gitIgnore.exists()) {
            try {
                dir.mkdirs();
                MoreFileUtils.write(gitIgnore, "# created by maven-timeline-extension\n*\n"
                    .getBytes(StandardCharsets.UTF_8));
            } catch (RuntimeException e) {
                LOGGER.debug("Failed to write {}: {}", gitIgnore, e.toString());
            }
        }
    }

    File getReportFile() {
        return new File(dir, REPORT_FILE);
    }

    void start() {
        flush();
        worker.start();
    }

    private void run() {
        while (active) {
            try {
                Thread.sleep(FLUSH_INTERVAL_MS);
            } catch (InterruptedException e) {
                return;
            }
            flush();
        }
    }

    /**
     * Enqueues an event line {@code {"e": type, ...fields}}.
     */
    void emit(String type, Map<String, ?> fields) {
        ObjectNode node = JsonSerializers.createObjectNode();
        node.put("e", type);
        node.setAll(JsonSerializers.toObjectNode(fields));
        pending.add(JsonSerializers.toCompactString(node));
    }

    /**
     * Enqueues an event line {@code {"e": type, ...fields, ...properties of pojo}}.
     */
    void emit(String type, Map<String, ?> fields, Object pojo) {
        ObjectNode node = JsonSerializers.createObjectNode();
        node.put("e", type);
        node.setAll(JsonSerializers.toObjectNode(fields));
        node.setAll(JsonSerializers.toObjectNode(pojo));
        pending.add(JsonSerializers.toCompactString(node));
    }

    /**
     * Stops the writer, replaces the live page with the final report and appends the {@code end} event, so that
     * a polling page reloads into the final report.
     */
    void finish(BigDecimal t, byte[] finalHtml) {
        active = false;
        worker.interrupt();
        try {
            worker.join(2000L);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        // pending events first (it may also recreate the live files deleted meanwhile)
        flush();
        Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("t", t);
        emit("end", fields);
        synchronized (this) {
            finished = true;
            try {
                MoreFileUtils.write(getReportFile(), finalHtml);
            } catch (RuntimeException e) {
                warn(e);
            }
        }
        flush();
    }

    synchronized void flush() {
        List<byte[]> newLines = new ArrayList<>();
        String line;
        while ((line = pending.poll()) != null) {
            newLines.add((line + "\n").getBytes(StandardCharsets.UTF_8));
        }
        lines.addAll(newLines);
        try {
            File eventsFile = new File(dir, EVENTS_FILE);
            if (writtenBytes < 0L || !eventsFile.isFile() || eventsFile.length() != writtenBytes) {
                // first write, or the files were deleted (mvn clean) or rewritten: recreate everything
                rewriteAll(eventsFile);
            } else if (!newLines.isEmpty()) {
                try (FileOutputStream out = new FileOutputStream(eventsFile, true)) {
                    for (byte[] bytes : newLines) {
                        out.write(bytes);
                        writtenBytes += bytes.length;
                    }
                }
            }
        } catch (IOException | RuntimeException e) {
            // force the full rewrite on the next attempt
            writtenBytes = -1L;
            warn(e);
        }
    }

    private void rewriteAll(File eventsFile) throws IOException {
        dir.mkdirs();
        if (!finished) {
            MoreFileUtils.write(getReportFile(), liveHtml);
        }
        MoreFileUtils.write(new File(dir, METADATA_FILE), metadata);
        long bytesCount = 0L;
        try (FileOutputStream out = new FileOutputStream(eventsFile)) {
            for (byte[] bytes : lines) {
                out.write(bytes);
                bytesCount += bytes.length;
            }
        }
        writtenBytes = bytesCount;
    }

    private void warn(Exception e) {
        if (!warned) {
            warned = true;
            LOGGER.warn("Failed to write the live build timeline to {}: {}", dir, e.toString());
        } else {
            LOGGER.debug("Failed to write the live build timeline to {}: {}", dir, e.toString());
        }
    }
}
