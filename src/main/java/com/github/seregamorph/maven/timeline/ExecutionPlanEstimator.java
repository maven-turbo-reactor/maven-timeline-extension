package com.github.seregamorph.maven.timeline;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import javax.annotation.Nullable;
import org.apache.maven.execution.MavenSession;
import org.apache.maven.lifecycle.MavenExecutionPlan;
import org.apache.maven.lifecycle.internal.LifecycleExecutionPlanCalculator;
import org.apache.maven.lifecycle.internal.LifecycleTaskSegmentCalculator;
import org.apache.maven.lifecycle.internal.TaskSegment;
import org.apache.maven.project.MavenProject;
import org.codehaus.plexus.PlexusContainer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Best-effort upfront estimate of the number of goals each module is going to execute, used by the progress bar of
 * the live report. It replays what Maven's {@code LifecycleStarter} does right after the session start (task segments,
 * then the execution plan of every project of each segment), without the mojo setup, so forked executions are not
 * included. It relies on Maven internals (stable across Maven 3.x and 4.x so far, binary compatible as the generic
 * {@code List<Object>} / {@code List<Task>} parameters erase to the same type): any failure just means there is no
 * upfront estimate, {@link GoalsProgress} then extrapolates from the modules already built.
 */
final class ExecutionPlanEstimator {

    private static final Logger logger = LoggerFactory.getLogger(ExecutionPlanEstimator.class);

    private ExecutionPlanEstimator() {
    }

    /**
     * Must be called on the main thread before the projects are built (session started): calculating the plan
     * resolves the missing plugin versions of the project models, as Maven does itself anyway right after.
     *
     * @return planned goals per module (modules whose plan failed are missing), or {@code null} if it could not be
     * estimated at all
     */
    @Nullable
    static Map<GroupArtifactId, Integer> estimate(PlexusContainer container, MavenSession session) {
        long startNanos = System.nanoTime();
        try {
            LifecycleTaskSegmentCalculator segmentCalculator = container.lookup(LifecycleTaskSegmentCalculator.class);
            LifecycleExecutionPlanCalculator planCalculator = container.lookup(LifecycleExecutionPlanCalculator.class);
            List<TaskSegment> segments = segmentCalculator.calculateTaskSegments(session);
            Map<GroupArtifactId, Integer> goals = new LinkedHashMap<>();
            for (TaskSegment segment : segments) {
                // aggregating goals run once, on the top level project (as BuildListCalculator does)
                List<MavenProject> projects = segment.isAggregating()
                    ? Collections.singletonList(session.getTopLevelProject())
                    : session.getProjects();
                for (MavenProject project : projects) {
                    GroupArtifactId id = new GroupArtifactId(project.getGroupId(), project.getArtifactId());
                    try {
                        MavenExecutionPlan plan = planCalculator.calculateExecutionPlan(
                            session, project, segment.getTasks(), false);
                        goals.merge(id, plan.getMojoExecutions().size(), Integer::sum);
                    } catch (Exception | LinkageError e) {
                        logger.debug("Failed to estimate the execution plan of {}: {}", id, e.toString());
                    }
                }
            }
            logger.debug("Estimated execution plan of {} modules in {} ms", goals.size(),
                (System.nanoTime() - startNanos) / 1_000_000L);
            return goals;
        } catch (Exception | LinkageError e) {
            logger.debug("Failed to estimate the execution plan: {}", e.toString());
            return null;
        }
    }
}
