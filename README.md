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

The sample interactive report [preview](https://maven-turbo-reactor.github.io/maven-timeline-extension/build-report.html):
<img src="docs/timeline.png" alt="Timeline" width="700"/>

The report is generated at `target/timeline/build-report.html` under the root project directory, it's a single HTML file
with the build data and the [D3.js](https://d3js.org/) chart library inlined, so viewing it needs no network access.
The report uses inline scripts, so a Content Security Policy must allow them for the report to render.

**Privacy:** all collected data stays local. The extension does not send any telemetry or build data anywhere — it
only writes the report files under `target/timeline/`, and the report itself makes no network requests (in the live
mode below it only fetches the sibling data files from the same directory).

### Live (progressive) report
Run the build with `-DtimelineLive=true` to watch it while it is running. The live report
`.mvn/target/timeline/build-report.html` (under the root project, so `mvn clean` does not delete it; a `.gitignore`
is created in `.mvn/target`) is written at the very beginning of the build, and it polls the build events which are
appended to `timeline-events.jsonl` (along with the fixed `timeline-metadata.json`) in the same directory. The
timeline grows as the build goes, the running goals pulse. Browsers block such requests for pages opened as
`file://`, so the directory should be served over HTTP, e.g. open the report via the IntelliJ IDEA built-in web
server, or run `python3 -m http.server -d .mvn/target/timeline`. When the build is over, the regular self-contained
`target/timeline/build-report.html` is generated as usual, the live page is replaced with the same report and the
open page reloads into it.

To set up the extension add to `.mvn/extensions.xml` in the root of the project
```xml
<extensions>
    <extension>
        <!-- https://github.com/maven-turbo-reactor/maven-timeline-extension -->
        <groupId>com.github.seregamorph</groupId>
        <artifactId>maven-timeline-extension</artifactId>
        <version>1.1</version>
    </extension>
</extensions>
```
