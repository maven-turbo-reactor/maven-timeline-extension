# Prometheus export (experimental)

Pushes everything the extension gathered to Prometheus and rebuilds `build-report.html` from Prometheus alone,
without the `build-data.json` written by the build.

```bash
docker compose -f prometheus/docker-compose.yml up -d            # Prometheus 3.x with the OTLP receiver
./mvnw install -DskipTests                                       # the extension (1.3-SNAPSHOT)
# in the project using the extension:
./mvnw verify -DtimelinePrometheusUrl=http://localhost:9090
# back here:
prometheus/report.sh --list
prometheus/report.sh                                             # latest build -> target/prometheus-report/
```

## How it works

At `afterSessionEnd`, `PrometheusExporter` sends a single OTLP/HTTP request (JSON, no extra dependencies) to
`/api/v1/otlp/v1/metrics`. Each sample carries its own timestamp, so this is a push of past data, not a scrape.
`otlp.translation_strategy: NoTranslation` keeps the names as sent. Every series has `build_id`, and
`job="maven-timeline"`, `instance=<build_id>`.

| series | sample time | value |
|---|---|---|
| `maven_timeline_metric_<field>` (one per `BuildData.Metric` field, generic) | build start + `t` | the field (`gc`: 0/1) |
| `maven_timeline_build_info{project,builder}` | build end | 1 |
| `maven_timeline_build_{start_timestamp_seconds,duration_seconds,serial_duration_seconds,threads,modules,total_goals}` | build end | |
| `maven_timeline_task_{start,end,duration}_seconds{module,thread}` | build end | seconds from build start |
| `maven_timeline_goal_{start,end,prepare,exec}_seconds{module,thread,idx,goal,type,phase,failed}` | build end | seconds from build start |

`PrometheusReportBuilder` finds the build (`last_over_time(...[30d])`), then fetches **all raw samples of the build
with one query**: `{__name__=~"maven_timeline_.+",build_id="…"}[<duration>s]` at the build end. A range selector
returns the raw samples without resampling. The results are regrouped into the `build-data.json` shape and rendered
with the unchanged page.

## Findings

- Round trip on `spring-test-smart-context` (12 tasks, 180 goals, 74 metric samples, 1.8k data points): identical
  report. The only loss is metric `t` truncated to milliseconds (Prometheus timestamps); goal/task times are kept to
  the microsecond because they are values, not timestamps.
- Gaps are lossy only by absence: untracked metrics (docker, disk I/O) have no series, so they stay hidden.
- The cost is cardinality: every goal of every build is a new series (~4 per goal). This is fine locally and for a
  modest CI history. At scale the spans belong in a tracing backend and only the `metric_*` series in Prometheus.
- What you get in return is cross-build PromQL, e.g.
  `max by (build_id) (max_over_time(maven_timeline_metric_heap_used[1h]))`, or the slowest goals across builds:
  `topk(10, maven_timeline_goal_end_seconds - maven_timeline_goal_start_seconds)`.
