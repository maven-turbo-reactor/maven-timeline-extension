package com.github.seregamorph.maven.timeline;

import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.IntConsumer;
import javax.annotation.Nullable;

/**
 * Running estimate of the total number of goals of the build, shown as a progress bar by the live report. The actual
 * set of goals is not fixed upfront (forked lifecycles, extensions altering the plan, builders entering a module
 * several times), so the estimate is corrected as the build goes:
 * <ul>
 *     <li>initially: the upfront plan of each module ({@link ExecutionPlanEstimator}), if available;</li>
 *     <li>when a module's lifecycle starts: the goals done so far plus its actual execution plan;</li>
 *     <li>when a module completes: exactly the goals it has done (until it is possibly entered again);</li>
 *     <li>a module is never expected to do fewer goals than it has done;</li>
 *     <li>modules with no plan known yet are expected to do the average of the known ones.</li>
 * </ul>
 * The goals counted are the ones reported to the timeline (the synthetic {@code <prepare>} excluded). The page keeps
 * the bar fail-safe on its own (never above the goals done plus running, never going backwards).
 */
final class GoalsProgress {

    private static final class Module {
        // -1 if unknown
        private int planned = -1;
        private int done;
    }

    private final Map<GroupArtifactId, Module> modules = new LinkedHashMap<>();
    private final IntConsumer totalListener;
    private int lastTotal = -1;

    /**
     * @param totalListener notified (under the lock, so in order) with the new total once it changes
     */
    GoalsProgress(IntConsumer totalListener) {
        this.totalListener = totalListener;
    }

    /**
     * Registers the modules of the reactor (before any of them is built).
     *
     * @param planned upfront plan per module, or {@code null} if not known
     */
    synchronized void reset(Collection<GroupArtifactId> ids, @Nullable Map<GroupArtifactId, Integer> planned) {
        modules.clear();
        for (GroupArtifactId id : ids) {
            Module module = new Module();
            if (planned != null) {
                Integer goals = planned.get(id);
                if (goals != null) {
                    module.planned = goals;
                }
            }
            modules.put(id, module);
        }
        notifyTotal();
    }

    synchronized void onLifecycleStart(GroupArtifactId id, int plannedGoals) {
        Module module = module(id);
        module.planned = module.done + plannedGoals;
        notifyTotal();
    }

    synchronized void onGoal(GroupArtifactId id) {
        module(id).done++;
        notifyTotal();
    }

    synchronized void onComplete(GroupArtifactId id) {
        Module module = module(id);
        module.planned = module.done;
        notifyTotal();
    }

    /**
     * @return estimated total number of goals, or -1 if there is nothing to estimate it from yet
     */
    synchronized int total() {
        int known = 0;
        long knownSum = 0L;
        for (Module module : modules.values()) {
            if (module.planned >= 0) {
                known++;
                knownSum += Math.max(module.planned, module.done);
            }
        }
        if (known == 0) {
            return -1;
        }
        long average = Math.round((double) knownSum / known);
        long total = knownSum;
        for (Module module : modules.values()) {
            if (module.planned < 0) {
                total += Math.max(average, module.done);
            }
        }
        return (int) Math.min(Integer.MAX_VALUE, total);
    }

    private Module module(GroupArtifactId id) {
        // a module not registered upfront (not expected) still counts once it shows up
        return modules.computeIfAbsent(id, $ -> new Module());
    }

    private void notifyTotal() {
        int total = total();
        if (total >= 0 && total != lastTotal) {
            lastTotal = total;
            totalListener.accept(total);
        }
    }
}
