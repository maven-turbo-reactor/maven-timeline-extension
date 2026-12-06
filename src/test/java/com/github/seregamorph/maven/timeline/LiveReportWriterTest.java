package com.github.seregamorph.maven.timeline;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.json.JsonMapper;
import java.io.File;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class LiveReportWriterTest {

    private static final JsonMapper MAPPER = new JsonMapper();

    @TempDir
    File tempDir;

    @Test
    public void shouldAppendEventsAsJsonLines() throws IOException {
        File dir = new File(tempDir, "timeline");
        LiveReportWriter writer = new LiveReportWriter(dir, bytes("live page"), 1000L, "multithreaded");
        writer.flush();
        assertEquals("live page", read(new File(dir, LiveReportWriter.REPORT_FILE)));
        JsonNode meta = MAPPER.readTree(new File(dir, LiveReportWriter.METADATA_FILE));
        assertEquals(1000L, meta.get("startEpochMs").asLong());
        assertEquals("multithreaded", meta.get("builder").asText());

        writer.emit("start", fields("module", "core", "start", new BigDecimal("0.250")));
        writer.emit("goal", fields("module", "core", "thread", 0),
            new BuildData.Goal("compiler:compile", "compile", "compile", BigDecimal.ZERO, BigDecimal.ONE,
                BigDecimal.ZERO, BigDecimal.ONE, false));
        writer.flush();

        List<JsonNode> events = readEvents(dir);
        assertEquals(2, events.size());
        assertEquals("start", events.get(0).get("e").asText());
        assertEquals(0.25d, events.get(0).get("start").asDouble());
        assertEquals("goal", events.get(1).get("e").asText());
        assertEquals("compiler:compile", events.get(1).get("name").asText());
        assertEquals("core", events.get(1).get("module").asText());
    }

    @Test
    public void shouldRecreateFilesDeletedByClean() throws IOException {
        File dir = new File(tempDir, "target/timeline");
        LiveReportWriter writer = new LiveReportWriter(dir, bytes("live page"), 1000L, null);
        writer.emit("session", fields("modules", 3));
        writer.flush();
        for (File file : dir.listFiles()) {
            Files.delete(file.toPath());
        }
        Files.delete(dir.toPath());

        writer.emit("metric", Collections.emptyMap(), Collections.singletonMap("active", 2));
        writer.flush();

        assertEquals("live page", read(new File(dir, LiveReportWriter.REPORT_FILE)));
        assertTrue(new File(dir, LiveReportWriter.METADATA_FILE).isFile());
        List<JsonNode> events = readEvents(dir);
        assertEquals(2, events.size());
        assertEquals("session", events.get(0).get("e").asText());
        assertEquals(2, events.get(1).get("active").asInt());
    }

    @Test
    public void shouldReplacePageWithFinalReportAndSignalEnd() throws IOException {
        File dir = new File(tempDir, "timeline");
        LiveReportWriter writer = new LiveReportWriter(dir, bytes("live page"), 1000L, null);
        writer.start();
        writer.emit("session", fields("modules", 1));
        writer.finish(new BigDecimal("12.500"), bytes("final report"));

        assertEquals("final report", read(new File(dir, LiveReportWriter.REPORT_FILE)));
        List<JsonNode> events = readEvents(dir);
        assertEquals("session", events.get(0).get("e").asText());
        JsonNode end = events.get(events.size() - 1);
        assertEquals("end", end.get("e").asText());
        assertEquals(12.5d, end.get("t").asDouble());

        // the final report is not replaced back by a later (e.g. after mvn clean) rewrite
        Files.delete(new File(dir, LiveReportWriter.EVENTS_FILE).toPath());
        writer.flush();
        assertEquals("final report", read(new File(dir, LiveReportWriter.REPORT_FILE)));
    }

    private static List<JsonNode> readEvents(File dir) throws IOException {
        String content = read(new File(dir, LiveReportWriter.EVENTS_FILE));
        assertTrue(content.endsWith("\n"));
        List<JsonNode> events = new java.util.ArrayList<>();
        for (String line : content.split("\n")) {
            events.add(MAPPER.readTree(line));
        }
        return events;
    }

    private static Map<String, Object> fields(Object... keyValues) {
        Map<String, Object> map = new LinkedHashMap<>();
        for (int i = 0; i < keyValues.length; i += 2) {
            map.put((String) keyValues[i], keyValues[i + 1]);
        }
        return map;
    }

    private static byte[] bytes(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    private static String read(File file) throws IOException {
        return new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
    }
}
