[![Maven Central Version](https://img.shields.io/maven-central/v/com.github.seregamorph/maven-timeline-extension?style=flat-square)](https://central.sonatype.com/artifact/com.github.seregamorph/maven-turbo-builder/overview)
[![License](https://img.shields.io/badge/License-Apache%202.0-blue.svg)](LICENSE)

# Maven Timeline extension
This extension generates Maven build task timeline report which shows how the worker threads are actually loaded while
building the project. Also, it shows aligned CPU, heap, threads and the artifact resolver IO charts.
The timeline can be zoomed to see smaller details. Before the maven goal execution the timeline has the "preparation" 
phase of any module which is mostly resolving the dependencies. A goal that failed the build is highlighted in red on 
the timeline (and pinned on the navigator), so a failed build report shows at a glance where and when it broke.
If `docker` CLI is available, the report also shows the number of running docker containers (total and the ones created
by [Testcontainers](https://testcontainers.com/)); the chart is hidden if no container was running during the build.
Disable docker tracking with `-DtimelineDocker=false`.
Run the build with `-DtimelineDiskIo=true` to also chart the disk I/O (read/write MB/s and op/s). It is system-wide,
so it includes forked JVMs (tests, compilers) as well as anything else running on the machine. It is read from
`/proc/diskstats` on Linux (or the cgroup `io.stat` inside a container) and `ioreg` on macOS; other OSes are not
supported. Most reads are served from the page cache on a warm machine, and writes show up when they are flushed to
disk, so the chart shows what the disk actually did, not the file reads and writes made by the build.

The sample interactive report [preview](https://maven-turbo-reactor.github.io/maven-timeline-extension/build-report.html):
<img src="docs/timeline.png" alt="Timeline" width="700"/>

The report is generated at `target/timeline/build-report.html` under the root project directory, it's a single HTML file
with the build data and the [D3.js](https://d3js.org/) chart library inlined, so viewing it needs no network access.
The report uses inline scripts, so a Content Security Policy must allow them for the report to render.

### Setup
To set up the extension add to `.mvn/extensions.xml` in the root of the project
```xml
<extensions>
    <extension>
        <!-- https://github.com/maven-turbo-reactor/maven-timeline-extension -->
        <groupId>com.github.seregamorph</groupId>
        <artifactId>maven-timeline-extension</artifactId>
        <version>1.2</version>
    </extension>
</extensions>
```

### Privacy
All collected data stays local. The extension does not send any telemetry or build data anywhere — it
only writes the report files under `target/timeline/`, and the report itself makes no network requests (in the live
mode below the page only polls the build's own server on `localhost`).

### Live (progressive) report (since version 1.2)
Run the build with `-DtimelineLive=true` to watch it while it is running. The extension starts a small embedded
HTTP server (the JDK built-in one, bound to the loopback interface only) and logs its URL at the very beginning of
the build, e.g. `Live build timeline at http://localhost:52817/`. Use `-DtimelineLiveOpen=true` to also open it in
the default browser automatically (it implies `-DtimelineLive=true`), and `-DtimelineLivePort=7337` to use a fixed port instead of an ephemeral one. The
timeline grows as the build goes, the running goals pulse. Nothing is written to disk for the live view. When the
build is over, the regular self-contained `target/timeline/build-report.html` is generated as usual and the server
is stopped; the open page freezes and shows the path of the final report.
See the live report [demo](https://maven-turbo-reactor.github.io/maven-timeline-extension/build-report-live.html)
(a replay of a recorded build).
