package com.github.seregamorph.maven.timeline;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.math.BigDecimal;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import javax.annotation.Nullable;

/**
 * EXPERIMENTAL: pushes the complete {@link BuildData} to Prometheus via its OTLP/HTTP receiver (JSON encoding),
 * so that the report can be reassembled from Prometheus only, see {@link PrometheusReportBuilder}.
 * <p>
 * Encoding (all series carry the {@code build_id} label, {@code job="maven-timeline"}, {@code instance=build_id}):
 * <ul>
 *     <li>sampled metrics: one gauge per {@link BuildData.Metric} field, {@code maven_timeline_metric_<field>}, a
 *     sample per collected point at its own wall-clock time ({@code build start + t});</li>
 *     <li>everything else (meta, tasks, goals) is not a time series but a set of values; these are single samples
 *     stamped at the build end. Times are relative to the build start in seconds (the values, not the sample
 *     timestamps, so the microsecond precision is preserved). Each goal is a series of its own (high cardinality
 *     by design: one series per goal per build).</li>
 * </ul>
 * The receiver must be enabled ({@code --web.enable-otlp-receiver}), with {@code otlp.translation_strategy:
 * NoTranslation} so that the names are kept as is.
 */
final class PrometheusExporter {

    static final String PREFIX = "maven_timeline_";
    static final String METRIC_PREFIX = PREFIX + "metric_";
    static final String BUILD_ID = "build_id";

    static final String BUILD_INFO = PREFIX + "build_info";
    static final String BUILD_START = PREFIX + "build_start_timestamp_seconds";
    static final String BUILD_DURATION = PREFIX + "build_duration_seconds";
    static final String BUILD_SERIAL_DURATION = PREFIX + "build_serial_duration_seconds";
    static final String BUILD_THREADS = PREFIX + "build_threads";
    static final String BUILD_MODULES = PREFIX + "build_modules";
    static final String BUILD_TOTAL_GOALS = PREFIX + "build_total_goals";

    static final String TASK_START = PREFIX + "task_start_seconds";
    static final String TASK_END = PREFIX + "task_end_seconds";
    static final String TASK_DUR = PREFIX + "task_duration_seconds";

    static final String GOAL_START = PREFIX + "goal_start_seconds";
    static final String GOAL_END = PREFIX + "goal_end_seconds";
    static final String GOAL_PREPARE = PREFIX + "goal_prepare_seconds";
    static final String GOAL_EXEC = PREFIX + "goal_exec_seconds";

    private static final String OTLP_PATH = "/api/v1/otlp/v1/metrics";

    private final String prometheusUrl;

    PrometheusExporter(String prometheusUrl) {
        this.prometheusUrl = prometheusUrl.replaceAll("/+$", "");
    }

    static String newBuildId(long startEpochMillis) {
        return new SimpleDateFormat("yyyyMMdd-HHmmss").format(new Date(startEpochMillis))
            + "-" + UUID.randomUUID().toString().substring(0, 8);
    }

    /**
     * @return number of exported data points
     */
    int export(BuildData buildData, String buildId, long startEpochMillis, @Nullable String project)
        throws IOException {
        Request request = new Request(buildId);
        BuildData.Meta meta = buildData.getMeta();
        long endMillis = startEpochMillis + meta.getDuration().movePointRight(3).longValue();

        Map<String, String> buildLabels = new LinkedHashMap<>();
        if (project != null) {
            buildLabels.put("project", project);
        }
        if (meta.getBuilder() != null) {
            buildLabels.put("builder", meta.getBuilder());
        }
        request.add(BUILD_INFO, endMillis, 1, buildLabels);
        request.add(BUILD_START, endMillis, startEpochMillis / 1000.0, null);
        request.add(BUILD_DURATION, endMillis, meta.getDuration().doubleValue(), null);
        request.add(BUILD_SERIAL_DURATION, endMillis, meta.getSerialDuration().doubleValue(), null);
        request.add(BUILD_THREADS, endMillis, meta.getThreads(), null);
        request.add(BUILD_MODULES, endMillis, meta.getModules(), null);
        request.add(BUILD_TOTAL_GOALS, endMillis, meta.getTotalGoals(), null);

        for (BuildData.Task task : buildData.getTasks()) {
            Map<String, String> taskLabels = new LinkedHashMap<>();
            taskLabels.put("module", task.getModule());
            taskLabels.put("thread", String.valueOf(task.getThread()));
            request.add(TASK_START, endMillis, task.getStart().doubleValue(), taskLabels);
            request.add(TASK_END, endMillis, task.getEnd().doubleValue(), taskLabels);
            // not derived from start/end: rounded from the exact nanos
            request.add(TASK_DUR, endMillis, task.getDur().doubleValue(), taskLabels);
            int idx = 0;
            for (BuildData.Goal goal : task.getGoals()) {
                Map<String, String> goalLabels = new LinkedHashMap<>(taskLabels);
                // keeps the order and distinguishes repeated goals
                goalLabels.put("idx", String.valueOf(idx++));
                goalLabels.put("goal", goal.getName());
                goalLabels.put("type", goal.getType());
                if (goal.getPhase() != null) {
                    goalLabels.put("phase", goal.getPhase());
                }
                if (goal.isFailed()) {
                    goalLabels.put("failed", "true");
                }
                request.add(GOAL_START, endMillis, goal.getStart().doubleValue(), goalLabels);
                request.add(GOAL_END, endMillis, goal.getEnd().doubleValue(), goalLabels);
                request.add(GOAL_PREPARE, endMillis, goal.getPrepareDur().doubleValue(), goalLabels);
                request.add(GOAL_EXEC, endMillis, goal.getExecDur().doubleValue(), goalLabels);
            }
        }

        for (BuildData.Metric metric : buildData.getMetrics()) {
            long timeMillis = startEpochMillis + metric.getT().movePointRight(3).longValue();
            // generic: every serialized field (absent = not tracked), so new Metric fields are exported as well
            ObjectNode node = JsonSerializers.toObjectNode(metric);
            Iterator<Map.Entry<String, JsonNode>> fields = node.fields();
            while (fields.hasNext()) {
                Map.Entry<String, JsonNode> field = fields.next();
                JsonNode value = field.getValue();
                if ("t".equals(field.getKey()) || value.isNull()) {
                    continue;
                }
                double v = value.isBoolean() ? (value.booleanValue() ? 1 : 0) : value.doubleValue();
                request.add(METRIC_PREFIX + toSnakeCase(field.getKey()), timeMillis, v, null);
            }
        }

        post(JsonSerializers.toCompactString(request.toJson()).getBytes(StandardCharsets.UTF_8));
        return request.dataPoints;
    }

    private void post(byte[] body) throws IOException {
        HttpURLConnection connection = (HttpURLConnection) new URL(prometheusUrl + OTLP_PATH).openConnection();
        try {
            connection.setConnectTimeout(5_000);
            connection.setReadTimeout(30_000);
            connection.setRequestMethod("POST");
            connection.setDoOutput(true);
            connection.setRequestProperty("Content-Type", "application/json");
            connection.setFixedLengthStreamingMode(body.length);
            try (OutputStream out = connection.getOutputStream()) {
                out.write(body);
            }
            int code = connection.getResponseCode();
            if (code / 100 != 2) {
                throw new IOException("Prometheus OTLP receiver responded with HTTP " + code + ": "
                    + readError(connection));
            }
        } finally {
            connection.disconnect();
        }
    }

    private static String readError(HttpURLConnection connection) throws IOException {
        InputStream errorStream = connection.getErrorStream();
        if (errorStream == null) {
            return "";
        }
        try (InputStream in = errorStream) {
            java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream();
            byte[] buffer = new byte[4096];
            int read;
            while ((read = in.read(buffer)) != -1 && bytes.size() < 4096) {
                bytes.write(buffer, 0, read);
            }
            return new String(bytes.toByteArray(), StandardCharsets.UTF_8).trim();
        }
    }

    static String toSnakeCase(String camelCase) {
        return camelCase.replaceAll("([a-z0-9])([A-Z])", "$1_$2").toLowerCase();
    }

    static String toCamelCase(String snakeCase) {
        StringBuilder sb = new StringBuilder();
        boolean upper = false;
        for (char c : snakeCase.toCharArray()) {
            if (c == '_') {
                upper = true;
            } else {
                sb.append(upper ? Character.toUpperCase(c) : c);
                upper = false;
            }
        }
        return sb.toString();
    }

    /**
     * A single OTLP export request: gauges keyed by name, data points in insertion order.
     */
    private static final class Request {

        private final String buildId;
        private final Map<String, ArrayNode> gauges = new LinkedHashMap<>();
        private int dataPoints;

        private Request(String buildId) {
            this.buildId = buildId;
        }

        void add(String name, long timeMillis, double value, @Nullable Map<String, String> labels) {
            ObjectNode point = JsonSerializers.createObjectNode();
            ArrayNode attributes = point.putArray("attributes");
            attribute(attributes, BUILD_ID, buildId);
            if (labels != null) {
                labels.forEach((key, labelValue) -> attribute(attributes, key, labelValue));
            }
            // a string, as the OTLP JSON mapping encodes 64-bit integers
            point.put("timeUnixNano", BigDecimal.valueOf(timeMillis).movePointRight(6).toPlainString());
            point.put("asDouble", value);
            gauges.computeIfAbsent(name, $ -> JsonSerializers.createObjectNode().arrayNode()).add(point);
            dataPoints++;
        }

        ObjectNode toJson() {
            ObjectNode root = JsonSerializers.createObjectNode();
            ObjectNode resourceMetrics = root.putArray("resourceMetrics").addObject();
            ArrayNode resourceAttributes = resourceMetrics.putObject("resource").putArray("attributes");
            // mapped to the job and instance labels by Prometheus
            attribute(resourceAttributes, "service.name", "maven-timeline");
            attribute(resourceAttributes, "service.instance.id", buildId);
            ObjectNode scopeMetrics = resourceMetrics.putArray("scopeMetrics").addObject();
            scopeMetrics.putObject("scope").put("name", "maven-timeline-extension");
            ArrayNode metrics = scopeMetrics.putArray("metrics");
            gauges.forEach((name, points) -> {
                ObjectNode metric = metrics.addObject();
                metric.put("name", name);
                metric.putObject("gauge").set("dataPoints", points);
            });
            return root;
        }

        private static void attribute(ArrayNode attributes, String key, String value) {
            ObjectNode attribute = attributes.addObject();
            attribute.put("key", key);
            attribute.putObject("value").put("stringValue", value);
        }
    }
}
