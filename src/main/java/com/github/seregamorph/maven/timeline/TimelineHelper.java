package com.github.seregamorph.maven.timeline;

import java.math.BigDecimal;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;
import java.util.stream.Collectors;
import javax.annotation.Nullable;
import javax.inject.Inject;
import javax.inject.Singleton;
import org.apache.maven.execution.ExecutionEvent;
import org.apache.maven.execution.MavenSession;
import org.apache.maven.execution.MojoExecutionEvent;
import org.apache.maven.execution.ProjectExecutionEvent;
import org.apache.maven.plugin.MojoExecution;
import org.apache.maven.project.MavenProject;

/**
 * @author Sergey Chernov
 */
@Singleton
public class TimelineHelper {

    private static final String PREPARE_GOAL = "<prepare>";

    final ResolverIoStats resolverIoStats;

    private boolean initialized;
    private long startNanos;
    private volatile long startEpochMillis;
    private AtomicInteger workerThreadCounter;
    private ThreadLocal<Integer> currentWorkerThreadId;
    /**
     * Finish time of the last goal recorded by the thread, used to keep the synthetic {@link #PREPARE_GOAL} of a
     * module from overlapping goals of other modules the thread has been executing meanwhile.
     */
    private ThreadLocal<long[]> lastFinishedNanos;
    private Map<Integer, Map<GroupArtifactId, ModuleData>> threadModules;
    private Map<GroupArtifactId, ProjectData> projects;
    private MetricsCollector metricsCollector;
    /**
     * Writer of the progressive report, null unless enabled with {@code -DtimelineLive=true}.
     */
    @Nullable
    private volatile LiveReportServer liveServer;
    /**
     * Artifact ids shared by several modules of the reactor, see {@link #getDuplicateArtifactIds}.
     */
    private volatile Set<String> duplicateArtifactIds = Collections.emptySet();
    /**
     * Estimate of the total number of goals for the progress bar of the live report, null unless it is enabled.
     */
    @Nullable
    private volatile GoalsProgress goalsProgress;

    @Inject
    public TimelineHelper(ResolverIoStats resolverIoStats) {
        this.resolverIoStats = resolverIoStats;
    }

    /**
     * Goals of a single module executed on a single worker thread. With the Maven 3 reactor builders (and the Maven 4
     * multithreaded one) a module is built by one thread, so there is exactly one such entry per module. The Maven 4
     * concurrent builder may run the steps of a module (setup, any phase, teardown) on arbitrary pool threads, so
     * a module can have several entries, one per thread it ran goals on.
     */
    private static class ModuleData {

        private final List<CompleteGoal> completeGoals = new ArrayList<>();

        @Nullable
        private StartedGoal startedGoal;
    }

    /**
     * Thread independent lifecycle of a module.
     */
    private static class ProjectData {

        private final long startedNanos;

        /**
         * Set by the thread that adds the synthetic {@link #PREPARE_GOAL}.
         */
        private final AtomicBoolean prepareAdded = new AtomicBoolean();

        /**
         * Set by the thread that emits the live start event of the synthetic {@link #PREPARE_GOAL}. The project
         * execution may be entered more than once (e.g. by the half-life builder, which builds the main and the test
         * part of a module on different threads), while there is a single {@link #PREPARE_GOAL} per project.
         */
        private final AtomicBoolean prepareStartEmitted = new AtomicBoolean();

        private volatile long finishedNanos;

        /**
         * Finish time of the last goal of the project (on any thread).
         */
        private final AtomicLong lastGoalFinishedNanos = new AtomicLong(Long.MIN_VALUE);

        private ProjectData(long startedNanos) {
            this.startedNanos = startedNanos;
        }
    }

    private static class StartedGoal {
        private final long startedNanosGoal;

        private long preparedGoalNanos;

        private StartedGoal(long startedNanosGoal) {
            this.startedNanosGoal = startedNanosGoal;
        }
    }

    private static class CompleteGoal {
        /**
         * "${pluginName}:${goalName}@${executionId}"
         */
        private final String name;
        /**
         * Coarse goal classification used to color the timeline, see {@link #goalType}.
         */
        private final String type;
        @Nullable
        private final String phase;
        private final long startedNanos;
        private final long preparedNanos;
        private final long finishedNanos;
        /**
         * False if the mojo threw (the goal failed), reported to the timeline as a failure highlight.
         */
        private final boolean success;

        private CompleteGoal(String name, String type, @Nullable String phase,
                             long startedNanos, long preparedNanos, long finishedNanos, boolean success) {
            this.name = name;
            this.type = type;
            this.phase = phase;
            this.startedNanos = startedNanos;
            this.preparedNanos = preparedNanos;
            this.finishedNanos = finishedNanos;
            this.success = success;
        }
    }

    boolean isInitialized() {
        return initialized;
    }

    void init(boolean trackDocker) {
        init(trackDocker, false, null);
    }

    void init(boolean trackDocker, boolean trackDiskIo, @Nullable LiveReportServer liveServer) {
        resolverIoStats.reset();

        startNanos = System.nanoTime();
        startEpochMillis = System.currentTimeMillis();
        LiveReportServer previousLiveServer = this.liveServer;
        if (previousLiveServer != null && previousLiveServer != liveServer) {
            // Maven daemon: the previous build did not complete (afterSessionEnd was not called)
            previousLiveServer.stop();
        }
        this.liveServer = liveServer;
        duplicateArtifactIds = Collections.emptySet();
        goalsProgress = liveServer == null ? null
            : new GoalsProgress(total -> liveServer.emit("plan", Collections.singletonMap("total", total)));
        DockerContainersCollector dockerContainersCollector = trackDocker ? new DockerContainersCollector() : null;
        DiskIoCollector diskIoCollector = trackDiskIo ? DiskIoCollector.create() : null;
        metricsCollector = new MetricsCollector(resolverIoStats, dockerContainersCollector, diskIoCollector,
            liveServer == null ? null : metric -> liveServer.emit("metric", Collections.emptyMap(), metric),
            startNanos);
        // reset state to be maven daemon compatible
        workerThreadCounter = new AtomicInteger();
        // start with 0
        currentWorkerThreadId = ThreadLocal.withInitial(workerThreadCounter::getAndIncrement);
        lastFinishedNanos = ThreadLocal.withInitial(() -> new long[]{Long.MIN_VALUE});
        threadModules = Collections.synchronizedMap(new LinkedHashMap<>());
        projects = new ConcurrentHashMap<>();
        if (dockerContainersCollector != null) {
            dockerContainersCollector.start();
        }
        if (diskIoCollector != null) {
            diskIoCollector.start();
        }
        metricsCollector.start();
        initialized = true;
    }

    /**
     * Wall-clock time of the build start (the origin of the relative times in {@link BuildData}).
     */
    long getStartEpochMillis() {
        return startEpochMillis;
    }

    @Nullable
    LiveReportServer getLiveServer() {
        return liveServer;
    }

    /**
     * Called once the reactor is known (before the projects are built).
     */
    void onProjectsRead(MavenSession session) {
        duplicateArtifactIds = getDuplicateArtifactIds(session);
        LiveReportServer liveServer = this.liveServer;
        if (liveServer != null) {
            Map<String, Object> fields = new LinkedHashMap<>();
            fields.put("modules", session.getProjects().size());
            fields.put("builder", session.getRequest() == null ? null : session.getRequest().getBuilderId());
            liveServer.emit("session", fields);
        }
        GoalsProgress goalsProgress = this.goalsProgress;
        if (goalsProgress != null) {
            // the upfront plan (if any) comes with the session start
            goalsProgress.reset(groupArtifactIds(session), null);
        }
    }

    /**
     * Whether {@link #onSessionStarted} needs the upfront execution plan estimate.
     */
    boolean isGoalsProgressTracked() {
        return goalsProgress != null;
    }

    /**
     * Called when the session starts, right before the projects are built (after all the lifecycle participants).
     *
     * @param plannedGoals upfront estimate of the goals per module, null if not known
     */
    void onSessionStarted(MavenSession session, @Nullable Map<GroupArtifactId, Integer> plannedGoals) {
        GoalsProgress goalsProgress = this.goalsProgress;
        if (goalsProgress != null) {
            goalsProgress.reset(groupArtifactIds(session), plannedGoals);
        }
    }

    private static List<GroupArtifactId> groupArtifactIds(MavenSession session) {
        return session.getProjects().stream()
            .map(TimelineHelper::groupArtifactId)
            .collect(Collectors.toList());
    }

    void beforeProjectExecution(ProjectExecutionEvent event) {
        metricsCollector.incActiveTasks();
        // initializes the project start time
        ProjectData projectData = getProjectData(event.getProject());
        // the project may be built by several threads (Maven 4 concurrent builder), so the entry of this one
        // is only a placeholder, it is dropped in complete() if the thread did not execute any goal of the project
        getModuleData(event.getProject());
        // a repeated project execution (half-life builder) gets no <prepare> of its own: it would never be completed
        // (the final report shows the wait for the previous part as the prepare part of its first goal)
        if (liveServer != null && !projectData.prepareAdded.get()
            && projectData.prepareStartEmitted.compareAndSet(false, true)) {
            long prepareStart = Math.max(projectData.startedNanos, lastFinishedNanos.get()[0]);
            emitStarted(event.getProject(), PREPARE_GOAL, PREPARE_GOAL, null, prepareStart);
        }
    }

    void beforeProjectLifecycleExecution(ProjectExecutionEvent event) {
        // duration between beforeProjectExecution and beforeProjectLifecycleExecution is a preparation phase,
        // before any plugin goal is executed
        GoalsProgress goalsProgress = this.goalsProgress;
        List<MojoExecution> executionPlan = event.getExecutionPlan();
        if (goalsProgress != null && executionPlan != null) {
            goalsProgress.onLifecycleStart(groupArtifactId(event.getProject()), executionPlan.size());
        }
    }

    void onMojoStarted(ExecutionEvent executionEvent) {
        // called before beforeMojoExecution(MojoExecutionEvent)
        ModuleData moduleData = getModuleData(executionEvent.getProject());
        ProjectData projectData = getProjectData(executionEvent.getProject());
        // The span between the project start and its first goal, shown on the thread that executes the first goal
        // (with the Maven 4 concurrent builder it may differ from the one that started the project).
        long now = System.nanoTime();
        long startedGoalNanos = now;
        if (!projectData.prepareAdded.compareAndSet(false, true)) {
            // (a goal that is already in progress on this thread means a forked execution: it is not extended)
            // Time since this thread and the project were both free again, up to the mojo start. In the Maven 4
            // concurrent builder dependencies of a step are resolved right before its first mojo starts (the
            // thread is busy with it, but no event is fired), so this interval is reported as the preparation
            // part of the goal. For the other builders it is the negligible time between two goals.
            long readyNanos = Math.max(lastFinishedNanos.get()[0], projectData.lastGoalFinishedNanos.get());
            if (moduleData.startedGoal == null && readyNanos != Long.MIN_VALUE && readyNanos < now) {
                startedGoalNanos = readyNanos;
            }
        } else {
            // the thread may have been busy with goals of other modules after the project started (Maven 4
            // concurrent builder), the preparation is what is left after them: lanes stay exclusive
            long prepareStart = Math.max(projectData.startedNanos, lastFinishedNanos.get()[0]);
            addCompleteGoal(executionEvent.getProject(), moduleData, new CompleteGoal(
                PREPARE_GOAL, PREPARE_GOAL, null,
                prepareStart, prepareStart, now, true));
        }
        moduleData.startedGoal = new StartedGoal(startedGoalNanos);
        if (liveServer != null) {
            MojoExecution mojoExecution = executionEvent.getMojoExecution();
            emitStarted(executionEvent.getProject(), goalName(mojoExecution),
                goalType(MojoUtils.getMojoPhase(mojoExecution)), mojoExecution.getLifecyclePhase(),
                startedGoalNanos);
        }
    }

    void beforeMojoExecution(MojoExecutionEvent event) {
        ModuleData moduleData = getModuleData(event.getProject());
        if (moduleData.startedGoal != null) {
            moduleData.startedGoal.preparedGoalNanos = System.nanoTime();
        }
    }

    void onCompleteMojo(MojoExecutionEvent event, boolean success) {
    }

    void onMojoComplete(ExecutionEvent event, boolean success) {
        // called after onCompleteMojo(MojoExecutionEvent, boolean)
        ModuleData moduleData = getModuleData(event.getProject());

        MojoExecution mojoExecution = event.getMojoExecution();
        String goalName = goalName(mojoExecution);
        String phase = MojoUtils.getMojoPhase(mojoExecution);
        String type = goalType(phase);
        // may be null if this mojo forked a lifecycle: the nested MojoStarted/MojoSucceeded pair of the
        // forked executions has already consumed the startedGoal of the enclosing one
        if (moduleData.startedGoal != null) {
            long preparedGoalNanos = moduleData.startedGoal.preparedGoalNanos == 0L ?
                moduleData.startedGoal.startedNanosGoal : moduleData.startedGoal.preparedGoalNanos;
            // hint: mojoExecution.getLifecyclePhase() can be null for CLI executions
            CompleteGoal completeGoal = new CompleteGoal(goalName, type, mojoExecution.getLifecyclePhase(),
                moduleData.startedGoal.startedNanosGoal, preparedGoalNanos, System.nanoTime(), success);
            addCompleteGoal(event.getProject(), moduleData, completeGoal);
            moduleData.startedGoal = null;
            markFinished(getProjectData(event.getProject()), completeGoal.finishedNanos);
        } else if (!success) {
            // there is no measured span to report, yet a failure should never be silently dropped from the
            // timeline: record a zero-length goal at the failure moment, the report renders it as a marker
            long failedNanos = System.nanoTime();
            addCompleteGoal(event.getProject(), moduleData, new CompleteGoal(goalName, type,
                mojoExecution.getLifecyclePhase(), failedNanos, failedNanos, failedNanos, false));
            markFinished(getProjectData(event.getProject()), failedNanos);
        }
    }

    /**
     * "${pluginName}:${goalName}@${executionId}", the plugin name and the execution id are omitted when redundant
     */
    private static String goalName(MojoExecution mojoExecution) {
        String pluginName = getPluginName(mojoExecution.getArtifactId());
        String goal = mojoExecution.getGoal();
        String executionId = mojoExecution.getExecutionId();
        return (pluginName.equals(goal) ? pluginName : pluginName + ":" + goal)
            + (goal.equals(executionId) ? "" : "@" + executionId);
    }

    private void addCompleteGoal(MavenProject project, ModuleData moduleData, CompleteGoal completeGoal) {
        moduleData.completeGoals.add(completeGoal);
        LiveReportServer liveServer = this.liveServer;
        if (liveServer != null) {
            liveServer.emit("goal", liveFields(project), toBuildGoal(completeGoal));
        }
        GoalsProgress goalsProgress = this.goalsProgress;
        if (goalsProgress != null && !PREPARE_GOAL.equals(completeGoal.name)) {
            goalsProgress.onGoal(groupArtifactId(project));
        }
    }

    private void emitStarted(MavenProject project, String goalName, String type, @Nullable String phase,
                             long startedNanos) {
        LiveReportServer liveServer = this.liveServer;
        if (liveServer != null) {
            Map<String, Object> fields = liveFields(project);
            fields.put("name", goalName);
            fields.put("type", type);
            if (phase != null) {
                fields.put("phase", phase);
            }
            fields.put("start", fromStartSec(startedNanos));
            liveServer.emit("start", fields);
        }
    }

    private Map<String, Object> liveFields(MavenProject project) {
        Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("module", moduleName(groupArtifactId(project), duplicateArtifactIds));
        fields.put("thread", currentWorkerThreadId.get());
        return fields;
    }

    private static String moduleName(GroupArtifactId groupArtifactId, Set<String> duplicateArtifactIds) {
        return duplicateArtifactIds.contains(groupArtifactId.artifactId()) ?
            groupArtifactId.toString() : groupArtifactId.artifactId();
    }

    private BuildData.Goal toBuildGoal(CompleteGoal completeGoal) {
        return new BuildData.Goal(
            completeGoal.name,
            completeGoal.type,
            completeGoal.phase,
            fromStartSec(completeGoal.startedNanos),
            fromStartSec(completeGoal.finishedNanos),
            TimeFormatUtils.nanosToSeconds(completeGoal.preparedNanos - completeGoal.startedNanos),
            TimeFormatUtils.nanosToSeconds(completeGoal.finishedNanos - completeGoal.preparedNanos),
            !completeGoal.success
        );
    }

    private void markFinished(ProjectData projectData, long nanos) {
        projectData.lastGoalFinishedNanos.accumulateAndGet(nanos, Math::max);
        markFinished(nanos);
    }

    private void markFinished(long nanos) {
        long[] last = lastFinishedNanos.get();
        last[0] = Math.max(last[0], nanos);
    }

    static String getPluginName(String pluginArtifactId) {
        if (pluginArtifactId.startsWith("maven-") && pluginArtifactId.endsWith("-plugin")) {
            return pluginArtifactId.substring(6, pluginArtifactId.length() - 7);
        }
        if (pluginArtifactId.endsWith("-maven-plugin")) {
            return pluginArtifactId.substring(0, pluginArtifactId.length() - 13);
        }
        return pluginArtifactId;
    }

    /**
     * Coarse classification of a goal based on the lifecycle phase it is bound to, used by the report to color
     * timeline atoms. Returns one of {@code "generate-sources"}, {@code "compile"}, {@code "generate-test-sources"},
     * {@code "test-compile"}, {@code "test"}, {@code "deploy"}, or {@code "other"} for everything else (the synthetic
     * {@code "<prepare>"} type is assigned separately).
     *
     * @param phase the lifecycle phase the mojo is bound to, may be {@code null} for directly invoked goals
     */
    static String goalType(@Nullable String phase) {
        if (phase == null) {
            return "other";
        }
        switch (phase) {
            case "generate-sources":
            case "process-sources":
            case "generate-resources":
            case "process-resources":
                return "generate-sources";
            case "compile":
                return "compile";
            case "generate-test-sources":
            case "process-test-sources":
            case "generate-test-resources":
            case "process-test-resources":
                return "generate-test-sources";
            case "test-compile":
                return "test-compile";
            case "test":
            case "integration-test":
                return "test";
            case "deploy":
                return "deploy";
            default:
                return "other";
        }
    }

    void onCompleteProject(ProjectExecutionEvent event, boolean success) {
        metricsCollector.decActiveTasks();
        ProjectData projectData = getProjectData(event.getProject());
        long now = System.nanoTime();
        if (projectData.prepareAdded.compareAndSet(false, true)) {
            // no goal was executed (e.g. nothing bound to the requested phases, or the dependency resolution
            // failed): the whole project span is the preparation, shown as the synthetic goal as well
            long prepareStart = Math.max(projectData.startedNanos, lastFinishedNanos.get()[0]);
            if (prepareStart < now) {
                addCompleteGoal(event.getProject(), getModuleData(event.getProject()), new CompleteGoal(
                    PREPARE_GOAL, PREPARE_GOAL, null,
                    prepareStart, prepareStart, now, true));
                markFinished(projectData, now);
            }
        }
        projectData.finishedNanos = now;
        GoalsProgress goalsProgress = this.goalsProgress;
        if (goalsProgress != null) {
            goalsProgress.onComplete(groupArtifactId(event.getProject()));
        }
    }

    private ProjectData getProjectData(MavenProject project) {
        return projects.computeIfAbsent(groupArtifactId(project), $ -> new ProjectData(System.nanoTime()));
    }

    private ModuleData getModuleData(MavenProject project) {
        Map<GroupArtifactId, ModuleData> modules = threadModules.computeIfAbsent(currentWorkerThreadId.get(),
            $ -> Collections.synchronizedMap(new LinkedHashMap<>()));
        GroupArtifactId groupArtifactId = groupArtifactId(project);
        // there should be no contention on moduleData as reactor builds them in a single thread
        return modules.computeIfAbsent(groupArtifactId, $ -> new ModuleData());
    }

    private BigDecimal fromStartSec(long timeNanos) {
        long durationNanos = timeNanos - startNanos;
        return TimeFormatUtils.nanosToSeconds(durationNanos);
    }

    BuildData complete(MavenSession session) {
        long finishedNanos = System.nanoTime();
        BigDecimal durationSec = fromStartSec(finishedNanos);
        List<BuildData.Task> tasks = new ArrayList<>();
        int totalGoals = 0;
        Duration totalSerialTime = Duration.ZERO;
        Set<String> duplicateArtifactIds = getDuplicateArtifactIds(session);
        // modules having no goals at all (are still shown, on the thread which started them)
        Set<GroupArtifactId> singleEntryProjects = new HashSet<>();
        Set<GroupArtifactId> projectsWithGoals = new HashSet<>();
        synchronized (threadModules) {
            for (Map<GroupArtifactId, ModuleData> modules : threadModules.values()) {
                for (Map.Entry<GroupArtifactId, ModuleData> e : modules.entrySet()) {
                    if (!e.getValue().completeGoals.isEmpty()) {
                        projectsWithGoals.add(e.getKey());
                    }
                }
            }
            for (Map<GroupArtifactId, ModuleData> modules : threadModules.values()) {
                for (GroupArtifactId id : modules.keySet()) {
                    if (!projectsWithGoals.contains(id)) {
                        singleEntryProjects.add(id);
                    }
                }
            }
        }
        for (Map.Entry<Integer, Map<GroupArtifactId, ModuleData>> entry : threadModules.entrySet()) {
            int threadId = entry.getKey();
            for (Map.Entry<GroupArtifactId, ModuleData> moduleDataEntry : entry.getValue().entrySet()) {
                GroupArtifactId groupArtifactId = moduleDataEntry.getKey();
                ModuleData moduleData = moduleDataEntry.getValue();
                List<BuildData.Goal> goals = new ArrayList<>();
                for (CompleteGoal completeGoal : moduleData.completeGoals) {
                    if (!PREPARE_GOAL.equals(completeGoal.name)) {
                        totalGoals++;
                    }
                    totalSerialTime = totalSerialTime.plus(
                        Duration.ofNanos(completeGoal.finishedNanos - completeGoal.startedNanos));
                    goals.add(toBuildGoal(completeGoal));
                }
                String moduleName = moduleName(groupArtifactId, duplicateArtifactIds);
                ProjectData projectData = projects.get(groupArtifactId);
                long startedNanos = projectData == null ? startNanos : projectData.startedNanos;
                long finishedModuleNanos = projectData == null || projectData.finishedNanos == 0L ?
                    finishedNanos : projectData.finishedNanos;
                if (!moduleData.completeGoals.isEmpty()) {
                    // the module can be built by several threads, so the task bounds the goals of this thread
                    startedNanos = Long.MAX_VALUE;
                    finishedModuleNanos = Long.MIN_VALUE;
                    for (CompleteGoal completeGoal : moduleData.completeGoals) {
                        startedNanos = Math.min(startedNanos, completeGoal.startedNanos);
                        finishedModuleNanos = Math.max(finishedModuleNanos, completeGoal.finishedNanos);
                    }
                } else if (!singleEntryProjects.contains(groupArtifactId)) {
                    // placeholder of a thread that did not execute goals of this module
                    continue;
                }
                tasks.add(new BuildData.Task(
                    moduleName,
                    threadId,
                    fromStartSec(startedNanos), fromStartSec(finishedModuleNanos),
                    TimeFormatUtils.nanosToSeconds(finishedModuleNanos - startedNanos),
                    goals
                ));
            }
        }
        List<BuildData.Metric> metrics = metricsCollector.getMetrics();
        int modulesNumber = session.getAllProjects().size();
        BuildData.Meta meta = new BuildData.Meta(
            workerThreadCounter.get(),
            session.getRequest() == null ? null : session.getRequest().getBuilderId(),
            modulesNumber,
            totalGoals,
            durationSec,
            TimeFormatUtils.toSeconds(totalSerialTime));
        return new BuildData(
            meta,
            tasks,
            metrics
        );
    }

    /**
     * If there is more than 1 module with the same artifactId, distinguish it with "${groupId}:" prefix
     */
    private static Set<String> getDuplicateArtifactIds(MavenSession session) {
        return session.getAllProjects().stream()
            .map(MavenProject::getArtifactId)
            .collect(Collectors.groupingBy(Function.identity(), Collectors.counting()))
            .entrySet()
            .stream()
            .filter(p -> p.getValue() > 1)
            .map(Map.Entry::getKey)
            .collect(Collectors.toSet());
    }

    private static GroupArtifactId groupArtifactId(MavenProject project) {
        return new GroupArtifactId(project.getGroupId(), project.getArtifactId());
    }
}
