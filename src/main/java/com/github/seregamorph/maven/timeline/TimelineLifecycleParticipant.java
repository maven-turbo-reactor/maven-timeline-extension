package com.github.seregamorph.maven.timeline;

import java.io.File;
import java.io.IOException;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import javax.annotation.Nullable;
import javax.inject.Inject;
import javax.inject.Named;
import org.apache.maven.AbstractMavenLifecycleParticipant;
import org.apache.maven.SessionScoped;
import org.apache.maven.execution.MavenSession;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * @author Sergey Chernov
 */
@SessionScoped
@Named
public class TimelineLifecycleParticipant extends AbstractMavenLifecycleParticipant {

    private static final Logger logger = LoggerFactory.getLogger(TimelineLifecycleParticipant.class);

    /**
     * When set to {@code true} (as a system property, user property, or root project property),
     * the report is emitted as a {@code build-report.html} plus a separate {@code build-data.json}
     * that the HTML fetches at runtime. By default a single self-contained {@code build-report.html}
     * is produced with the build data inlined.
     */
    static final String JSON_REPORT_PROPERTY = "timelineJsonReport";

    /**
     * When set to {@code false} (as a system or user property), running docker containers are not tracked.
     * By default they are listed via the {@code docker ps} CLI, if available.
     */
    static final String DOCKER_PROPERTY = "timelineDocker";

    /**
     * When set to {@code true} (as a system or user property), the system-wide disk I/O (read/write MB/s and op/s
     * of the physical disks) is tracked. Supported on Linux ({@code /proc/diskstats}, or the cgroup {@code io.stat}
     * within a container) and macOS ({@code ioreg}). Disabled by default.
     */
    static final String DISK_IO_PROPERTY = "timelineDiskIo";

    /**
     * When set to {@code true} (as a system or user property), the build can be watched while it is running: an
     * embedded HTTP server on the loopback interface serves the live report, which polls the build events. The
     * server is stopped when the build is over; the regular report is generated as usual.
     */
    static final String LIVE_PROPERTY = "timelineLive";

    /**
     * Port of the live report server (system or user property), an ephemeral one by default.
     */
    static final String LIVE_PORT_PROPERTY = "timelineLivePort";

    /**
     * When set to {@code true} (as a system or user property), the live report is opened in the default browser.
     * Implies {@link #LIVE_PROPERTY}.
     */
    static final String LIVE_OPEN_PROPERTY = "timelineLiveOpen";

    /**
     * EXPERIMENTAL: base URL of a Prometheus server (system or user property, e.g. {@code http://localhost:9090})
     * to push the complete build data to via its OTLP receiver, see {@link PrometheusExporter}.
     */
    static final String PROMETHEUS_URL_PROPERTY = "timelinePrometheusUrl";

    private static final String REPORT_TEMPLATE = "static/build-report.html";
    private static final String D3_SCRIPT = "static/d3.min.js";

    // token in static/build-report.html replaced with the inlined JSON for the self-contained report
    private static final String BUILD_DATA_PLACEHOLDER = "__TIMELINE_BUILD_DATA__";
    // token in static/build-report.html replaced with the bundled D3 library, so the report does not need a CDN
    private static final String D3_PLACEHOLDER = "__TIMELINE_D3_JS__";
    // replaces BUILD_DATA_PLACEHOLDER in the live report, which polls timeline-events.jsonl
    static final String LIVE_TOKEN = "live";

    private final TimelineHelper timelineHelper;

    @Inject
    public TimelineLifecycleParticipant(TimelineHelper timelineHelper) {
        this.timelineHelper = timelineHelper;
    }

    @SuppressWarnings("StatementWithEmptyBody")
    @Override
    public void afterSessionStart(MavenSession session) {
        // Implementation notice: this method is called once in CLI execution, once in Maven execution via IDEA
        // (specifies "idea.version" property) and once in IDEA import (IDEA also specifies "idea.version" and
        // "idea.maven.embedder.version" properties).
        // But it is NOT executed if the extension is defined via <build><extensions> in pom.xml
        if (IdeaImportSupport.isIdeaImport(session)) {
            // Skip init as the afterSessionEnd(MavenSession) is never called,
            // so should not start the daemon threads
        } else {
            logger.info("Starting build timeline metrics gathering");
            boolean trackDocker = !"false".equals(MavenPropertyUtils.getProperty(session, DOCKER_PROPERTY));
            boolean trackDiskIo = MavenPropertyUtils.isTrue(MavenPropertyUtils.getProperty(session, DISK_IO_PROPERTY));
            // timelineLiveOpen implies timelineLive
            boolean liveOpen = MavenPropertyUtils.isTrue(MavenPropertyUtils.getProperty(session, LIVE_OPEN_PROPERTY));
            LiveReportServer liveServer = null;
            if (liveOpen || MavenPropertyUtils.isTrue(MavenPropertyUtils.getProperty(session, LIVE_PROPERTY))) {
                liveServer = startLiveServer(session);
            }
            this.timelineHelper.init(trackDocker, trackDiskIo, liveServer);
            if (liveServer != null) {
                String url = liveServer.getUrl();
                logger.info("Live build timeline at {}", url);
                if (liveOpen) {
                    BrowserLauncher.open(url);
                }
            }
        }
    }

    @Override
    public void afterProjectsRead(MavenSession session) {
        // Implementation notice: this method is called once in CLI execution with the whole set of modules,
        // same for run Maven from IDEA (specifies "idea.version" property), but
        // runs once PER EACH module during the IDEA import.
        // It is also executed if the extension is defined via <build><extensions> in pom.xml
        if (timelineHelper.isInitialized()) {
            timelineHelper.onProjectsRead(session);
        }
    }

    @Override
    public void afterSessionEnd(MavenSession session) {
        // Implementation notice: this method is called once in CLI execution, same while running Maven from IDEA
        // and never during the IDEA reimport
        // It is also executed if the extension is defined via <build><extensions> in pom.xml
        if (!timelineHelper.isInitialized()) {
            // Return to reinsure avoiding failure
            return;
        }
        LiveReportServer liveServer = timelineHelper.getLiveServer();
        BigDecimal duration = null;
        try {
            BuildData buildData = timelineHelper.complete(session);
            duration = buildData.getMeta().getDuration();
            writeReport(session, buildData);
            exportToPrometheus(session, buildData);
        } finally {
            if (liveServer != null) {
                // signals the end to the live page (waiting briefly for its last poll) and stops the server
                liveServer.finish(duration);
            }
        }
    }

    private void writeReport(MavenSession session, BuildData buildData) {
        File timelineDir = getTimelineDir(session);
        timelineDir.mkdirs();

        String json = new String(JsonSerializers.serialize(buildData), StandardCharsets.UTF_8);
        File buildReportHtmlFile = new File(timelineDir, "build-report.html");

        boolean jsonReport = MavenPropertyUtils.isTrue(
            MavenPropertyUtils.getProperty(session, session.getTopLevelProject(), JSON_REPORT_PROPERTY));
        if (jsonReport) {
            // separate JSON file; the HTML fetches build-data.json at runtime
            File buildDataFile = new File(timelineDir, "build-data.json");
            MoreFileUtils.write(buildDataFile, json.getBytes(StandardCharsets.UTF_8));
            MoreFileUtils.write(buildReportHtmlFile, renderReport(null).getBytes(StandardCharsets.UTF_8));
        } else {
            // single self-contained report with the build data inlined
            MoreFileUtils.write(buildReportHtmlFile, renderReport(json).getBytes(StandardCharsets.UTF_8));
        }
        logger.info("Build timeline report generated at {}", buildReportHtmlFile);
    }

    private void exportToPrometheus(MavenSession session, BuildData buildData) {
        String prometheusUrl = MavenPropertyUtils.getProperty(session, PROMETHEUS_URL_PROPERTY);
        if (prometheusUrl == null || prometheusUrl.trim().isEmpty()) {
            return;
        }
        long startEpochMillis = timelineHelper.getStartEpochMillis();
        String buildId = PrometheusExporter.newBuildId(startEpochMillis);
        String project = session.getTopLevelProject() == null ? null : session.getTopLevelProject().getArtifactId();
        try {
            int dataPoints = new PrometheusExporter(prometheusUrl.trim())
                .export(buildData, buildId, startEpochMillis, project);
            logger.info("Build timeline exported to Prometheus {} as build_id={} ({} data points)",
                prometheusUrl, buildId, dataPoints);
        } catch (IOException | RuntimeException e) {
            logger.warn("Failed to export the build timeline to Prometheus {}: {}", prometheusUrl, e.toString());
        }
    }

    @Nullable
    private LiveReportServer startLiveServer(MavenSession session) {
        String portValue = MavenPropertyUtils.getProperty(session, LIVE_PORT_PROPERTY);
        LiveReportServer liveServer = null;
        try {
            int port = portValue == null || portValue.trim().isEmpty() ? 0 : Integer.parseInt(portValue.trim());
            liveServer = new LiveReportServer(renderReport(LIVE_TOKEN).getBytes(StandardCharsets.UTF_8),
                // the build time origin of the page: TimelineHelper.init() is right after
                System.currentTimeMillis(),
                session.getRequest() == null ? null : session.getRequest().getBuilderId(),
                new File(getTimelineDir(session), "build-report.html").getAbsolutePath());
            liveServer.start(port);
            return liveServer;
        } catch (IOException | RuntimeException | LinkageError e) {
            // port busy, invalid port, or the JDK HTTP server is not available
            logger.warn("Failed to start the live build timeline server: {}", e.toString());
            if (liveServer != null) {
                liveServer.stop();
            }
            return null;
        }
    }

    private static File getTimelineDir(MavenSession session) {
        File targetDir = new File(session.getExecutionRootDirectory(), "target");
        return new File(targetDir, "timeline");
    }

    /**
     * Renders the report page with the bundled D3 library inlined.
     *
     * @param json build data to inline, or {@code null} to keep the placeholder so that the page fetches
     *             {@code build-data.json}
     */
    static String renderReport(@Nullable String json) {
        String d3 = requireInlineable(readUtf8(D3_SCRIPT), D3_SCRIPT);
        // D3 goes in first, so that a D3 token inside the build data is not expanded
        String html = readUtf8(REPORT_TEMPLATE).replace(D3_PLACEHOLDER, d3);
        return json == null ? html : html.replace(BUILD_DATA_PLACEHOLDER, json);
    }

    /**
     * Rejects text that would end the enclosing {@code <script>} element early or change how the HTML parser
     * reads it.
     */
    static String requireInlineable(String script, String resource) {
        String lowerCase = script.toLowerCase(Locale.ROOT);
        for (String token : new String[]{"</script", "<script", "<!--"}) {
            if (lowerCase.contains(token)) {
                throw new IllegalStateException(String.format(
                    "Resource [%s] contains [%s] and cannot be inlined into a <script> element", resource, token));
            }
        }
        return script;
    }

    private static String readUtf8(String resource) {
        return new String(ClasspathResources.readBytes(resource), StandardCharsets.UTF_8);
    }
}
