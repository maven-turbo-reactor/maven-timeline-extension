package com.github.seregamorph.maven.timeline;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.apache.maven.execution.ExecutionEvent;
import org.apache.maven.execution.MavenSession;
import org.apache.maven.execution.ProjectExecutionEvent;
import org.apache.maven.model.Plugin;
import org.apache.maven.plugin.MojoExecution;
import org.apache.maven.project.MavenProject;
import org.junit.jupiter.api.Test;

class TimelineHelperLiveTest {

    /**
     * The half-life builder enters the execution of a module twice (main and test part) on different threads: the
     * synthetic {@code <prepare>} must be started once, and every live {@code start} must get its {@code goal}.
     */
    @Test
    public void shouldEmitSinglePrepareWhenProjectExecutionIsEnteredOnSeveralThreads() throws Exception {
        List<Map<String, Object>> events = Collections.synchronizedList(new ArrayList<>());
        LiveReportServer liveServer = new LiveReportServer(new byte[0], 0L, "half-life", null) {
            @Override
            void emit(String type, Map<String, ?> fields) {
                record(type, fields);
            }

            @Override
            void emit(String type, Map<String, ?> fields, Object pojo) {
                Map<String, Object> all = new LinkedHashMap<>(fields);
                all.put("name", JsonSerializers.toObjectNode(pojo).get("name").asText());
                record(type, all);
            }

            private void record(String type, Map<String, ?> fields) {
                if (type.equals("start") || type.equals("goal")) {
                    Map<String, Object> event = new LinkedHashMap<>(fields);
                    event.put("e", type);
                    events.add(event);
                }
            }
        };

        TimelineHelper helper = new TimelineHelper(new ResolverIoStats());
        helper.init(false, false, liveServer);

        MavenProject project = new MavenProject();
        project.setGroupId("g");
        project.setArtifactId("module");
        ProjectExecutionEvent projectEvent = new ProjectExecutionEvent(null, project);

        // main part
        runOnThread(() -> {
            helper.beforeProjectExecution(projectEvent);
            runMojo(helper, project, "compile");
            helper.onCompleteProject(projectEvent, true);
        });
        // test part, on another thread
        runOnThread(() -> {
            helper.beforeProjectExecution(projectEvent);
            runMojo(helper, project, "test");
            helper.onCompleteProject(projectEvent, true);
        });

        List<String> starts = new ArrayList<>();
        List<String> goals = new ArrayList<>();
        for (Map<String, Object> event : events) {
            String key = event.get("module") + "|" + event.get("name");
            (event.get("e").equals("start") ? starts : goals).add(key);
        }
        assertEquals(1, starts.stream().filter(s -> s.endsWith("|<prepare>")).count(), events.toString());
        assertEquals(starts, goals, events.toString());
    }

    private static void runMojo(TimelineHelper helper, MavenProject project, String goal) {
        Plugin plugin = new Plugin();
        plugin.setGroupId("org.apache.maven.plugins");
        plugin.setArtifactId("maven-" + goal + "-plugin");
        MojoExecution mojoExecution = new MojoExecution(plugin, goal, "default-" + goal);
        mojoExecution.setLifecyclePhase(goal);
        ExecutionEvent event = new ExecutionEvent() {
            @Override
            public Type getType() {
                return Type.MojoStarted;
            }

            @Override
            public MavenSession getSession() {
                return null;
            }

            @Override
            public MavenProject getProject() {
                return project;
            }

            @Override
            public MojoExecution getMojoExecution() {
                return mojoExecution;
            }

            @Override
            public Exception getException() {
                return null;
            }
        };
        helper.onMojoStarted(event);
        helper.onMojoComplete(event, true);
    }

    private static void runOnThread(Runnable runnable) throws InterruptedException {
        Thread thread = new Thread(runnable);
        thread.start();
        thread.join();
    }
}
