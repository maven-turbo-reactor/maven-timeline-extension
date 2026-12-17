package com.github.seregamorph.maven.timeline;

import static com.github.seregamorph.maven.timeline.PrometheusExporter.BUILD_DURATION;
import static com.github.seregamorph.maven.timeline.PrometheusExporter.BUILD_ID;
import static com.github.seregamorph.maven.timeline.PrometheusExporter.BUILD_INFO;
import static com.github.seregamorph.maven.timeline.PrometheusExporter.BUILD_MODULES;
import static com.github.seregamorph.maven.timeline.PrometheusExporter.BUILD_SERIAL_DURATION;
import static com.github.seregamorph.maven.timeline.PrometheusExporter.BUILD_START;
import static com.github.seregamorph.maven.timeline.PrometheusExporter.BUILD_THREADS;
import static com.github.seregamorph.maven.timeline.PrometheusExporter.BUILD_TOTAL_GOALS;
import static com.github.seregamorph.maven.timeline.PrometheusExporter.GOAL_END;
import static com.github.seregamorph.maven.timeline.PrometheusExporter.GOAL_EXEC;
import static com.github.seregamorph.maven.timeline.PrometheusExporter.GOAL_PREPARE;
import static com.github.seregamorph.maven.timeline.PrometheusExporter.GOAL_START;
import static com.github.seregamorph.maven.timeline.PrometheusExporter.METRIC_PREFIX;
import static com.github.seregamorph.maven.timeline.PrometheusExporter.PREFIX;
import static com.github.seregamorph.maven.timeline.PrometheusExporter.TASK_DUR;
import static com.github.seregamorph.maven.timeline.PrometheusExporter.TASK_END;
import static com.github.seregamorph.maven.timeline.PrometheusExporter.TASK_START;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * EXPERIMENTAL: reassembles the build report from the data pushed by {@link PrometheusExporter}, querying the
 * Prometheus HTTP API only (no local files of the build are used).
 * <pre>
 * java -cp ... com.github.seregamorph.maven.timeline.PrometheusReportBuilder \
 *     [--url http://localhost:9090] [--build-id ID | --list] [--lookback 30d] [--out target/prometheus-report]
 * </pre>
 * Without {@code --build-id} the latest build is taken.
 */
public final class PrometheusReportBuilder {

    private static final JsonMapper mapper = new JsonMapper();

    private final String prometheusUrl;

    PrometheusReportBuilder(String prometheusUrl) {
        this.prometheusUrl = prometheusUrl.replaceAll("/+$", "");
    }

    public static void main(String[] args) throws IOException {
        String url = "http://localhost:9090";
        String buildId = null;
        String lookback = "30d";
        File out = new File("target/prometheus-report");
        boolean list = false;
        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--url": url = args[++i]; break;
                case "--build-id": buildId = args[++i]; break;
                case "--lookback": lookback = args[++i]; break;
                case "--out": out = new File(args[++i]); break;
                case "--list": list = true; break;
                default: throw new IllegalArgumentException("Unknown argument " + args[i]);
            }
        }

        PrometheusReportBuilder builder = new PrometheusReportBuilder(url);
        List<BuildRef> builds = builder.listBuilds(lookback);
        if (list) {
            for (BuildRef build : builds) {
                System.out.println(build);
            }
            return;
        }
        BuildRef build = null;
        for (BuildRef candidate : builds) {
            if (buildId == null || candidate.buildId.equals(buildId)) {
                build = candidate;
            }
        }
        if (build == null) {
            throw new IllegalStateException("No build " + (buildId == null ? "" : buildId + " ")
                + "found in Prometheus " + url + " within " + lookback);
        }

        ObjectNode buildData = builder.load(build);
        out.mkdirs();
        String json = new String(JsonSerializers.serialize(buildData), StandardCharsets.UTF_8);
        MoreFileUtils.write(new File(out, "build-data.json"), json.getBytes(StandardCharsets.UTF_8));
        File html = new File(out, "build-report.html");
        MoreFileUtils.write(html,
            TimelineLifecycleParticipant.renderReport(json).getBytes(StandardCharsets.UTF_8));
        System.out.println("Report of " + build + " reassembled from Prometheus at " + html.getAbsolutePath());
    }

    /**
     * Builds known to Prometheus within the lookback window, oldest first.
     */
    List<BuildRef> listBuilds(String lookback) throws IOException {
        Map<String, BuildRef> builds = new LinkedHashMap<>();
        for (JsonNode series : query("last_over_time(" + BUILD_START + "[" + lookback + "])", null)) {
            BuildRef ref = new BuildRef(series.path("metric").path(BUILD_ID).asText());
            ref.startEpochSeconds = new BigDecimal(series.path("value").path(1).asText());
            builds.put(ref.buildId, ref);
        }
        for (JsonNode series : query("last_over_time(" + BUILD_DURATION + "[" + lookback + "])", null)) {
            BuildRef ref = builds.get(series.path("metric").path(BUILD_ID).asText());
            if (ref != null) {
                ref.durationSeconds = new BigDecimal(series.path("value").path(1).asText());
            }
        }
        for (JsonNode series : query("last_over_time(" + BUILD_INFO + "[" + lookback + "])", null)) {
            BuildRef ref = builds.get(series.path("metric").path(BUILD_ID).asText());
            if (ref != null) {
                ref.project = series.path("metric").path("project").asText(null);
            }
        }
        List<BuildRef> result = new ArrayList<>();
        for (BuildRef ref : builds.values()) {
            if (ref.durationSeconds != null) {
                result.add(ref);
            }
        }
        result.sort(Comparator.comparing(ref -> ref.startEpochSeconds));
        return result;
    }

    /**
     * Fetches all raw samples of the build with a single query and converts them to the {@code build-data.json}
     * shape consumed by the report page.
     */
    ObjectNode load(BuildRef build) throws IOException {
        long startMillis = build.startEpochSeconds.movePointRight(3).setScale(0, RoundingMode.HALF_UP).longValue();
        long endMillis = startMillis + build.durationSeconds.movePointRight(3).longValue();
        // range selectors return the raw samples (not resampled), the static ones are stamped at the build end
        long rangeSeconds = build.durationSeconds.longValue() + 2;
        String promql = "{__name__=~\"" + PREFIX + ".+\"," + BUILD_ID + "=\"" + build.buildId + "\"}"
            + "[" + rangeSeconds + "s]";
        String time = BigDecimal.valueOf(endMillis + 1000L).movePointLeft(3).toPlainString();

        ObjectNode meta = mapper.createObjectNode();
        Map<String, ObjectNode> tasks = new LinkedHashMap<>();
        Map<String, TreeMap<Integer, ObjectNode>> goals = new LinkedHashMap<>();
        TreeMap<Long, ObjectNode> metrics = new TreeMap<>();

        for (JsonNode series : query(promql, time)) {
            JsonNode labels = series.path("metric");
            String name = labels.path("__name__").asText();
            JsonNode values = series.path("values");
            if (name.startsWith(METRIC_PREFIX)) {
                String field = PrometheusExporter.toCamelCase(name.substring(METRIC_PREFIX.length()));
                boolean bool = isBooleanMetricField(field);
                for (JsonNode sample : values) {
                    long timestampMillis = new BigDecimal(sample.path(0).asText()).movePointRight(3).longValue();
                    ObjectNode metric = metrics.computeIfAbsent(timestampMillis, t -> {
                        ObjectNode node = mapper.createObjectNode();
                        node.put("t", BigDecimal.valueOf(t - startMillis).movePointLeft(3));
                        return node;
                    });
                    BigDecimal value = new BigDecimal(sample.path(1).asText());
                    if (bool) {
                        metric.put(field, value.signum() != 0);
                    } else {
                        metric.put(field, value);
                    }
                }
                continue;
            }
            // static series: the last (single) sample
            BigDecimal value = new BigDecimal(values.path(values.size() - 1).path(1).asText());
            String module = labels.path("module").asText();
            String thread = labels.path("thread").asText();
            String taskKey = thread + "\u0000" + module;
            switch (name) {
                case BUILD_THREADS: meta.put("threads", value.intValue()); break;
                case BUILD_MODULES: meta.put("modules", value.intValue()); break;
                case BUILD_TOTAL_GOALS: meta.put("totalGoals", value.intValue()); break;
                case BUILD_DURATION: meta.put("duration", value); break;
                case BUILD_SERIAL_DURATION: meta.put("serialDuration", value); break;
                case BUILD_INFO:
                    meta.put("builder", labels.path("builder").asText(null));
                    break;
                case TASK_START:
                case TASK_END:
                case TASK_DUR: {
                    ObjectNode task = tasks.computeIfAbsent(taskKey, k -> {
                        ObjectNode node = mapper.createObjectNode();
                        node.put("module", module);
                        node.put("thread", Integer.parseInt(thread));
                        return node;
                    });
                    task.put(TASK_START.equals(name) ? "start" : TASK_END.equals(name) ? "end" : "dur", value);
                    break;
                }
                case GOAL_START:
                case GOAL_END:
                case GOAL_PREPARE:
                case GOAL_EXEC: {
                    ObjectNode goal = goals.computeIfAbsent(taskKey, k -> new TreeMap<>())
                        .computeIfAbsent(labels.path("idx").asInt(), idx -> {
                            ObjectNode node = mapper.createObjectNode();
                            node.put("name", labels.path("goal").asText());
                            node.put("type", labels.path("type").asText());
                            node.put("phase", labels.path("phase").asText(null));
                            if (labels.path("failed").asBoolean()) {
                                node.put("failed", true);
                            }
                            return node;
                        });
                    goal.put(goalField(name), value);
                    break;
                }
                default:
                    // e.g. build start timestamp, already known
            }
        }

        List<ObjectNode> sortedTasks = new ArrayList<>(tasks.values());
        sortedTasks.sort(Comparator.<ObjectNode>comparingInt(task -> task.path("thread").asInt())
            .thenComparing(task -> task.path("start").decimalValue()));
        ArrayNode tasksArray = mapper.createArrayNode();
        for (ObjectNode task : sortedTasks) {
            if (!task.has("dur")) {
                task.put("dur", task.path("end").decimalValue().subtract(task.path("start").decimalValue()));
            }
            ArrayNode goalsArray = task.putArray("goals");
            TreeMap<Integer, ObjectNode> taskGoals = goals.get(task.path("thread").asText() + "\u0000"
                + task.path("module").asText());
            if (taskGoals != null) {
                taskGoals.values().forEach(goalsArray::add);
            }
            tasksArray.add(task);
        }

        ObjectNode buildData = mapper.createObjectNode();
        buildData.set("meta", meta);
        buildData.set("tasks", tasksArray);
        buildData.putArray("metrics").addAll(metrics.values());
        return buildData;
    }

    private static String goalField(String name) {
        switch (name) {
            case GOAL_START: return "start";
            case GOAL_END: return "end";
            case GOAL_PREPARE: return "prepareDur";
            default: return "execDur";
        }
    }

    private static boolean isBooleanMetricField(String field) {
        try {
            return BuildData.Metric.class.getMethod(
                "is" + Character.toUpperCase(field.charAt(0)) + field.substring(1)).getReturnType() == boolean.class;
        } catch (NoSuchMethodException e) {
            return false;
        }
    }

    private JsonNode query(String promql, String time) throws IOException {
        String url = prometheusUrl + "/api/v1/query?query=" + URLEncoder.encode(promql, "UTF-8")
            + (time == null ? "" : "&time=" + time);
        HttpURLConnection connection = (HttpURLConnection) new URL(url).openConnection();
        try {
            connection.setConnectTimeout(5_000);
            connection.setReadTimeout(60_000);
            int code = connection.getResponseCode();
            InputStream body = code / 100 == 2 ? connection.getInputStream() : connection.getErrorStream();
            JsonNode response;
            try (InputStream in = body) {
                response = mapper.readTree(in);
            }
            if (code / 100 != 2 || !"success".equals(response.path("status").asText())) {
                throw new IOException("Prometheus query [" + promql + "] failed with HTTP " + code + ": "
                    + response.path("error").asText());
            }
            return response.path("data").path("result");
        } finally {
            connection.disconnect();
        }
    }

    static final class BuildRef {

        final String buildId;
        BigDecimal startEpochSeconds;
        BigDecimal durationSeconds;
        String project;

        BuildRef(String buildId) {
            this.buildId = buildId;
        }

        @Override
        public String toString() {
            return buildId + " (project=" + project + ", duration=" + durationSeconds + "s)";
        }
    }
}
