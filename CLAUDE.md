# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## What this is

A Maven core extension (loaded via `.mvn/extensions.xml`, not a plugin) that records a build's timeline (per worker
thread, module and goal) plus sampled CPU/heap/threads/resolver-IO metrics, and writes an interactive D3.js report to
`target/timeline/build-report.html` under the execution root. It must work on both Maven 3 and Maven 4.

## Commands

```bash
./mvnw clean install                                   # build + tests (Maven 3.9.x via wrapper)
./mvnw test -Dtest=TimelineHelperTest                  # single test class
./mvnw test -Dtest=TimelineHelperTest#shouldClassifyGoalType   # single test method
```

- `.mvn/maven.config` sets `-T1 --strict-checksums -e`.
- Bytecode target is Java 1.8 (inherited from parent `maven-turbo-reactor-parent`) — don't use newer language/API
  features. Tests use JUnit Jupiter.
- To try the extension on a real build, `install` it and reference the `-SNAPSHOT` version from another project's
  `.mvn/extensions.xml`. The `Debug 8000` IDEA run config attaches to `mvnDebug` (port 8000).
- Set `-DtimelineJsonReport=true` (system/user/root-project property) to emit `build-report.html` + a separate
  `build-data.json` instead of the self-contained single file — handy when iterating on the HTML.

## Architecture

All components are JSR-330 beans discovered by Sisu. **Any new `@Named` component must be listed in
`src/main/resources/META-INF/sisu/javax.inject.Named`** (the index is hand-maintained, not generated).

`TimelineHelper` (singleton) is the central state holder; the other components are thin adapters feeding it:

- `TimelineLifecycleParticipant` — `afterSessionStart` calls `TimelineHelper.init()` (starts `MetricsCollector`
  daemon thread); `afterSessionEnd` calls `complete()` to build `BuildData`, serializes it with Jackson
  (`JsonSerializers`) and writes the report. Init is skipped during IntelliJ IDEA import (`IdeaImportSupport`,
  detected via `idea.maven.embedder.version`) because `afterSessionEnd` is never called there.
- `TimelineProjectExecutionListener` / `TimelineMojoExecutionListener` — project/mojo lifecycle callbacks. Every
  callback is guarded by `timelineHelper.isInitialized()`.
- `TimelineEventSpy` — receives `ExecutionEvent`s (MojoStarted/Succeeded/Failed drive goal spans) and Aether
  `RepositoryEvent`s (download/deploy transfers recorded into `ResolverIoStats`).
- `DockerContainersCollector` (plain class, created in `init()`) — polls `docker ps` every second on its own daemon
  thread; `MetricsCollector` reads its latest snapshot into `Metric.dockerContainers`/`testcontainersContainers`
  (nulled out when no container was seen, so the report hides the chart). Testcontainers ones are matched by the
  `org.testcontainers*` label keys (Ryuk included). Opt out with `-DtimelineDocker=false`.
- `DiskIoCollector` (plain class, opt-in via `-DtimelineDiskIo=true`) — samples cumulative system-wide disk counters on
  its own daemon thread (Linux: `/proc/diskstats` physical disks, or cgroup v2 `io.stat` when in a cgroup namespace;
  macOS: `ioreg -c IOBlockStorageDriver`, once a second). `MetricsCollector.fillDiskIo` spreads the counter deltas
  over the sample windows into `Metric.diskRead/diskWrite/diskReadOps/diskWriteOps` (null when not tracked, so the
  report hides the chart).

Key details in `TimelineHelper`:
- Worker thread ids are assigned lazily via a `ThreadLocal` counter; state is reset in `init()` so the extension
  stays compatible with the Maven daemon (mvnd) where the singleton survives across builds.
- Each module's first span is a synthetic `<prepare>` goal (project start → first mojo start, mostly dependency
  resolution).
- Goals forking a lifecycle may arrive with `startedGoal == null`; failed ones are still recorded as zero-length
  markers so failures are never dropped.
- `goalType(phase)` maps lifecycle phases to coarse categories used for coloring in the report; keep it in sync with
  the legend/colors in `build-report.html` and with `TimelineHelperTest`.

### Report (`src/main/resources/static/build-report.html`)

A single static HTML/JS page. The Java side replaces the `__TIMELINE_D3_JS__` placeholder with D3, which the build
unpacks from the `org.webjars.npm:d3` jar (version `d3.version` in `pom.xml`) to `static/d3.min.js`. It replaces the
`__TIMELINE_BUILD_DATA__` placeholder in `<script id="buildData">` with the JSON; if the placeholder is left intact,
the page falls back to fetching `build-data.json`. The JSON shape is defined by `BuildData` (`meta`, `tasks[].goals[]`,
`metrics[]`) — changes to `BuildData` fields must be mirrored in the page's JS.

**Live mode** (`-DtimelineLive=true`, opt-in): `TimelineLifecycleParticipant.afterSessionStart` starts a
`LiveReportServer` (plain class, JDK `com.sun.net.httpserver.HttpServer` on the loopback interface, port
`-DtimelineLivePort`, ephemeral by default; `-DtimelineLiveOpen=true` opens the browser via `BrowserLauncher` and implies `timelineLive`). It
serves from memory, no files are written: `/` (`build-report.html` with the data placeholder replaced by the `live`
token), `timeline-metadata.json` (incl. the final report path) and `timeline-events.jsonl` (events `session`,
`start`, `goal`, `metric`, `plan`, `end` emitted by `TimelineHelper`/`MetricsCollector`; `Range: bytes=N-` supported), and
rejects foreign `Host` headers. `afterSessionEnd` writes the regular `target/timeline` report, then (in `finally`)
`LiveReportServer.finish()` appends `end`, waits (up to 3 s, only if a page is actively polling) until the event log
has been fully served, and stops the server — its dispatcher thread is non-daemon, so it must
always be stopped. The page freezes on `end` or once the server stops answering (running goals are then kept, cut at the last known
time), showing the final report path.
New or changed events must be mirrored in the page JS (`liveEvent`). The `plan` event (estimated total goals, re-sent
when it changes) drives the page's progress bar: `ExecutionPlanEstimator` computes the upfront plan on `SessionStarted`
via Maven internals (best-effort, any failure = no upfront estimate) and `GoalsProgress` corrects it at runtime; the
page keeps the bar fail-safe (total ≥ done + running, monotonic, < 100% until a successful end). Live metric samples carry approximate resolver
rates (trailing 1 s window); the final report recomputes them (transfers spread over their intervals, then averaged
over a centered 1 s window, `MetricsCollector.RESOLVER_WINDOW_SECONDS`).

`docs/` is the GitHub Pages site (`index.html` landing page, `build-report.html` sample report, `timeline.png`); it is a
separately updated copy, not generated from the resource.
